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
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import ski.chrzanow.foldableprojectview.gitignore.GitIgnoreChangeListener
import ski.chrzanow.foldableprojectview.gitignore.GitIgnoreIndexManager
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import ski.chrzanow.foldableprojectview.settings.FoldableProjectState
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor
import java.util.Timer
import java.util.TimerTask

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

    // 防抖机制 - 用于 FileStatusListener
    private val debounceTimer = Timer("FoldableProjectViewDebounce", true)
    private var debounceTask: TimerTask? = null
    private val debounceDelayMs = 1000L // 延迟1000ms，等待VCS状态稳定

    // 内部Disposable用于管理资源，注册到项目级服务
    private val disposable =
        Disposable {
            // 取消防抖任务
            debounceTask?.cancel()
            debounceTimer.cancel()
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
                                // 使用防抖机制，避免频繁刷新
                                debouncedRefreshProjectView()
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

        try {
            // 监听 GitIgnore 变化
            project.messageBus
                .connect(disposable)
                .subscribe(
                    GitIgnoreChangeListener.TOPIC,
                    object : GitIgnoreChangeListener {
                        override fun gitignoreChanged() {
                            if (settings.foldIgnoredFiles) {
                                refreshProjectView()
                            }
                        }
                    },
                )
        } catch (_: Exception) {
            // Ignore errors during plugin reload
        }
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
                !state.foldInAllDirectories && !isModule(parent, project) -> children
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

    private fun refreshProjectView() {
        // 直接刷新项目视图
        ApplicationManager.getApplication().invokeLater {
            projectView.currentProjectViewPane?.updateFromRoot(true)
        }
    }

    private fun debouncedRefreshProjectView() {
        // 取消之前的防抖任务
        debounceTask?.cancel()

        // 创建新的防抖任务
        debounceTask =
            object : TimerTask() {
                override fun run() {
                    refreshProjectView()
                }
            }

        // 延迟执行，等待VCS状态稳定
        debounceTimer.schedule(debounceTask, debounceDelayMs)
    }

    private fun isIgnoredFile(node: AbstractTreeNode<*>): Boolean {
        // 完全依赖 GitIgnore 管理器，不使用 VCS FileStatus
        // 这样可以避免 VCS 初始化时序问题导致的文件状态不稳定
        return when (node) {
            is ProjectViewNode -> {
                val file = node.virtualFile
                file?.let { gitIgnoreManager.isIgnored(it) } ?: false
            }
            else -> false
        }
    }

    private fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        return PathUtils.matchesGlobPattern(pattern, name)
    }
}
