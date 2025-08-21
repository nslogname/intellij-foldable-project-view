package ski.chrzanow.foldableprojectview.projectView

import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.TreeStructureProvider
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.module.ModuleUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessModuleDir
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import ski.chrzanow.foldableprojectview.gitignore.GitIgnoreIndexManager
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import ski.chrzanow.foldableprojectview.settings.FoldableProjectState
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor

class FoldableTreeStructureProvider(private val project: Project) : TreeStructureProvider {
    private val settings: FoldableProjectSettings by lazy {
        project.service<FoldableProjectSettings>()
    }
    private var previewState: FoldableProjectState? = null
    private val projectView = ProjectView.getInstance(project)
    private val state get() = previewState ?: settings

    // GitIgnore 索引管理器
    private val gitIgnoreManager: GitIgnoreIndexManager by lazy {
        GitIgnoreIndexManager.getInstance(project)
    }

    // 内部Disposable用于管理资源，注册到项目级服务
    private val disposable =
        Disposable {
            // 资源清理会自动处理
        }.also {
            // 注册到GitIgnoreIndexManager服务，而不是project
            Disposer.register(gitIgnoreManager, it)
        }

    init {
        try {
            // 使用内部disposable管理连接生命周期
            project.messageBus
                .connect(disposable)
                .subscribe(
                    FoldableProjectSettingsListener.TOPIC,
                    object : FoldableProjectSettingsListener {
                        override fun settingsChanged(settings: FoldableProjectSettings) {
                            refreshProjectView()
                        }
                    },
                )
        } catch (_: Exception) {
            // Ignore errors during plugin reload
        }

        try {
            FileStatusManager.getInstance(project).addFileStatusListener(
                object : FileStatusListener {
                    override fun fileStatusesChanged() {
                        try {
                            if (settings.foldIgnoredFiles) {
                                // 直接刷新项目视图
                                refreshProjectView()
                            }
                        } catch (_: Exception) {
                            // Ignore errors during plugin reload
                        }
                    }
                },
                disposable,
            )
        } catch (_: Exception) {
            // Ignore FileStatusManager errors in headless environment
        }

        // 监听.gitignore文件的变化
        setupGitignoreListener()
    }

    override fun modify(
        parent: AbstractTreeNode<*>,
        children: MutableCollection<AbstractTreeNode<*>>,
        viewSettings: ViewSettings?,
    ): Collection<AbstractTreeNode<*>> {
        return PerformanceMonitor.measureTime("modify", "children=${children.size}") {
            val project = parent.project ?: return@measureTime children

            when {
                !state.foldingEnabled -> children
                parent !is PsiDirectoryNode -> children
                !isModule(parent, project) -> children
                else -> {
                    val matched = children.match().toSet()
                    when {
                        state.hideAllGroups -> children - matched
                        state.hideEmptyGroups && matched.isEmpty() -> children
                        else -> children - matched + FoldableProjectViewNode(project, viewSettings, matched)
                    }
                }
            }
        }
    }

    fun withState(state: FoldableProjectState) {
        previewState = state
    }

    private fun isModule(
        node: PsiDirectoryNode,
        project: Project,
    ) = node.virtualFile?.let {
        ModuleUtil.findModuleForFile(it, project)?.guessModuleDir() == it
    } ?: false

    private fun MutableCollection<AbstractTreeNode<*>>.match() =
        PerformanceMonitor.measureTime("match", "nodes=${this.size}") {
            // 预处理模式，避免重复分割和处理
            val patterns =
                if (state.patterns?.isNotEmpty() == true) {
                    state.patterns
                        .caseInsensitive()
                        .split(' ')
                        .filter { it.isNotEmpty() }
                } else {
                    emptyList()
                }

            this
                .filter {
                    when (it) {
                        is PsiDirectoryNode -> state.foldDirectories
                        is PsiFileNode -> true
                        else -> false
                    }
                }
                .filter { node ->
                    // 检查是否匹配模式
                    val nameMatches =
                        if (patterns.isNotEmpty()) {
                            val name =
                                when (node) {
                                    is ProjectViewNode -> node.virtualFile?.name ?: node.name
                                    else -> node.name
                                }

                            // 只在需要时进行大小写转换
                            val targetName = if (state.caseInsensitive) name?.lowercase() else name

                            targetName?.let { target ->
                                patterns.any { pattern ->
                                    matchesGlobPattern(pattern, target)
                                }.also { matched ->
                                    if (matched) PerformanceMonitor.incrementCounter("match.pattern")
                                }
                            } ?: false
                        } else {
                            false
                        }

                    // 检查是否为被忽略的文件
                    val ignoredFileMatches =
                        if (state.foldIgnoredFiles) {
                            isIgnoredFile(node).also { ignored ->
                                if (ignored) PerformanceMonitor.incrementCounter("match.ignored")
                            }
                        } else {
                            false
                        }

                    // 只要满足其中一个条件就折叠
                    nameMatches || ignoredFileMatches
                }
        }

    private fun String?.caseInsensitive() =
        when {
            this == null -> ""
            state.caseInsensitive -> lowercase()
            else -> this
        }

    private fun setupGitignoreListener() {
        try {
            // 使用内部disposable管理连接生命周期
            val connection = project.messageBus.connect(disposable)
            connection.subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        if (!state.foldIgnoredFiles) return

                        // 只监听.gitignore文件的变化
                        val hasGitignoreChanges =
                            events.any { event ->
                                val file = event.file
                                file != null && file.name == ".gitignore"
                            }

                        if (hasGitignoreChanges) {
                            // 直接刷新项目视图（GitIgnoreIndexManager已经有防抖机制）
                            refreshProjectView()
                        }
                    }
                },
            )
        } catch (_: Exception) {
            // 如果监听器设置失败，不影响主要功能
        }
    }

    private fun refreshProjectView() {
        // 直接刷新项目视图
        ApplicationManager.getApplication().invokeLater {
            projectView.currentProjectViewPane?.updateFromRoot(true)
        }
    }

    private fun isIgnoredFile(node: AbstractTreeNode<*>): Boolean {
        // 简化的 GitIgnore 检测逻辑
        return when (node) {
            is ProjectViewNode -> {
                val file = node.virtualFile
                if (file != null) {
                    // 优先使用自定义 GitIgnore 管理器的检测结果
                    gitIgnoreManager.isIgnored(file) ||
                        // 备用：使用 IntelliJ 内置的文件状态检查
                        node.fileStatus == FileStatus.IGNORED
                } else {
                    // 如果没有虚拟文件，回退到文件状态检查
                    node.fileStatus == FileStatus.IGNORED
                }
            }
            else -> {
                // 对于其他类型的节点，使用文件状态检查
                node.fileStatus == FileStatus.IGNORED
            }
        }
    }

    private fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        return PathUtils.matchesGlobPattern(pattern, name)
    }
}
