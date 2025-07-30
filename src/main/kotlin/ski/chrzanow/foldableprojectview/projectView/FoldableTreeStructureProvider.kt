package ski.chrzanow.foldableprojectview.projectView

import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.TreeStructureProvider
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.module.ModuleUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessModuleDir
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import java.util.regex.Pattern
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import ski.chrzanow.foldableprojectview.settings.FoldableProjectState
import ski.chrzanow.foldableprojectview.gitignore.GitIgnoreIndexManager
import ski.chrzanow.foldableprojectview.indexing.ProjectIndexExclusionManager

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

    // 项目索引排除管理器
    private val indexExclusionManager: ProjectIndexExclusionManager by lazy {
        ProjectIndexExclusionManager.getInstance(project)
    }

    init {
        try {
            project.messageBus
                .connect(project)
                .subscribe(FoldableProjectSettingsListener.TOPIC, object : FoldableProjectSettingsListener {
                    override fun settingsChanged(settings: FoldableProjectSettings) {
                        refreshProjectView()
                    }
                })
        } catch (e: Exception) {
            // Ignore errors during plugin reload
        }

        try {
            FileStatusManager.getInstance(project).addFileStatusListener(object : FileStatusListener {
                override fun fileStatusesChanged() {
                    try {
                        if (settings.foldIgnoredFiles) {
                            // 直接刷新项目视图
                            refreshProjectView()
                        }
                    } catch (e: Exception) {
                        // Ignore errors during plugin reload
                    }
                }
            }, project)
        } catch (e: Exception) {
            // Ignore FileStatusManager errors in headless environment
        }

        // 监听.gitignore文件的变化
        setupGitignoreListener()

        // 设置索引管理器的回调
        setupIndexManagementCallbacks()
    }

    override fun modify(
        parent: AbstractTreeNode<*>,
        children: MutableCollection<AbstractTreeNode<*>>,
        viewSettings: ViewSettings?,
    ): Collection<AbstractTreeNode<*>> {
        val project = parent.project ?: return children

        return when {
            !state.foldingEnabled -> children
            parent !is PsiDirectoryNode -> children
            !isModule(parent, project) -> children
            else -> children.match().toSet().let { matched ->
                when {
                    state.hideAllGroups -> children - matched
                    state.hideEmptyGroups && matched.isEmpty() -> children
                    else -> children - matched + FoldableProjectViewNode(project, viewSettings, matched)
                }
            }
        }
    }

    fun withState(state: FoldableProjectState) {
        previewState = state
    }

    private fun isModule(node: PsiDirectoryNode, project: Project) = node.virtualFile?.let {
        ModuleUtil.findModuleForFile(it, project)?.guessModuleDir() == it
    } ?: false

    private fun MutableCollection<AbstractTreeNode<*>>.match() = this
        .filter {
            when (it) {
                is PsiDirectoryNode -> state.foldDirectories
                is PsiFileNode -> true
                else -> false
            }
        }
        .filter {
            when (it) {
                is ProjectViewNode -> it.virtualFile?.name ?: it.name
                else -> it.name
            }.caseInsensitive().let { name ->
                state.patterns
                    .caseInsensitive()
                    .split(' ')
                    .any { pattern -> matchesGlobPattern(pattern, name) }
            }.or(state.foldIgnoredFiles and isIgnoredFile(it))
        }

    private fun String?.caseInsensitive() = when {
        this == null -> ""
        state.caseInsensitive -> lowercase()
        else -> this
    }

    private fun setupGitignoreListener() {
        try {
            // 只有在用户启用自动索引管理时才监听
            if (!state.enableAutoIndexManagement) return

            val connection = project.messageBus.connect(project)
            connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (!state.foldIgnoredFiles || !state.enableAutoIndexManagement) return

                    // 只监听.gitignore文件的变化
                    val hasGitignoreChanges = events.any { event ->
                        val file = event.file
                        file != null && file.name == ".gitignore"
                    }

                    if (hasGitignoreChanges) {
                        // 直接刷新项目视图（新的管理器已经有防抖机制）
                        ApplicationManager.getApplication().invokeLater {
                            projectView.currentProjectViewPane?.updateFromRoot(true)
                        }
                    }
                }
            })
        } catch (e: Exception) {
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
        // 使用增强的 GitIgnore 检测
        return when (node) {
            is ProjectViewNode -> {
                val file = node.virtualFile
                if (file != null) {
                    // 优先使用 GitIgnore 管理器的检测结果
                    gitIgnoreManager.isIgnored(file) ||
                    // 备用：检查文件状态
                    node.fileStatus == FileStatus.IGNORED ||
                    // 检查是否被索引排除管理器排除
                    indexExclusionManager.isExcluded(file)
                } else {
                    // 如果没有虚拟文件，回退到简单检查
                    node.fileStatus == FileStatus.IGNORED
                }
            }
            else -> {
                // 对于其他类型的节点，使用简单检查
                node.fileStatus == FileStatus.IGNORED
            }
        }
    }

    private fun matchesGlobPattern(pattern: String, name: String): Boolean {
        if (pattern.isEmpty()) return false

        // Convert glob pattern to regex
        val regexPattern = pattern
            .replace(".", "\\.")
            .replace("*", ".*")
            .replace("?", ".")

        return try {
            Pattern.compile(regexPattern).matcher(name).matches()
        } catch (e: Exception) {
            false
        }
    }

    private fun setupIndexManagementCallbacks() {
        // 当 GitIgnore 管理器检测到变化时，同步更新项目视图
        gitIgnoreManager.addChangeCallback {
            if (state.enableAutoIndexManagement) {
                // 触发索引排除管理器更新
                indexExclusionManager.refreshExclusions()
                // 刷新项目视图
                refreshProjectView()
            }
        }
    }
}
