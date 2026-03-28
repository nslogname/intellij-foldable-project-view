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
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.util.concurrency.AppExecutorUtil
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import ski.chrzanow.foldableprojectview.settings.FoldableProjectState
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor
import ski.chrzanow.foldableprojectview.vcs.IgnoreProviderRegistry
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class FoldableTreeStructureProvider(private val project: Project) : TreeStructureProvider {
    private val settings: FoldableProjectSettings by lazy {
        project.service<FoldableProjectSettings>()
    }

    @Volatile
    private var previewState: FoldableProjectState? = null
    private val projectView = ProjectView.getInstance(project)
    private val state get() = previewState ?: settings

    // 模式预处理缓存，避免每次 modify() 都重新分割和处理。
    // @Volatile 保证多线程可见性；check-then-write 非原子，但并发时两个线程最多各计算
    // 一次相同结果并写入，最终值一致——属于有意为之的良性竞争，无需加锁。
    private data class PatternCache(
        val source: String?,
        val caseInsensitive: Boolean,
        val patterns: List<String>,
    )

    @Volatile
    private var patternCache = PatternCache(null, false, emptyList())

    private val ignoreRegistry: IgnoreProviderRegistry by lazy {
        IgnoreProviderRegistry.getInstance(project)
    }

    // 防抖机制 - 使用 AtomicReference 保证 cancel-reschedule 原子性
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val debounceTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val debounceDelayMs = 500L

    // 内部Disposable用于管理资源。
    // treeStructureProvider 扩展点每个 project 只实例化一次，与 project 生命周期对齐，
    // 因此注册到 project 是正确的父节点。
    private val disposable =
        Disposable {
            debounceTaskRef.getAndSet(null)?.cancel(false)
        }.also {
            Disposer.register(project, it)
        }

    init {
        if (!project.isDefault) {
            setupListeners()
        }
    }

    private fun setupListeners() {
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
        } catch (_: Throwable) {
            // Ignore FileStatusManager errors for default project or headless environment
        }

        try {
            project.messageBus
                .connect(disposable)
                .subscribe(
                    IgnoreRulesChangedListener.TOPIC,
                    IgnoreRulesChangedListener {
                        if (settings.foldIgnoredFiles) {
                            refreshProjectView()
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
            if (project.isDefault) return@measureTime children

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
    ): Boolean {
        val virtualFile = node.virtualFile ?: return false
        if (virtualFile.path == project.basePath) return true
        return ModuleManager.getInstance(project).modules.any { module ->
            ModuleRootManager.getInstance(module).contentRoots.any { root ->
                root == virtualFile
            }
        }
    }

    // 获取预处理后的模式列表（带缓存）
    private fun getProcessedPatterns(): List<String> {
        val currentPatterns = state.patterns
        val currentCaseInsensitive = state.caseInsensitive
        val cached = patternCache
        if (cached.source == currentPatterns && cached.caseInsensitive == currentCaseInsensitive) {
            return cached.patterns
        }
        val newPatterns =
            if (currentPatterns?.isNotEmpty() == true) {
                val processed = if (currentCaseInsensitive) currentPatterns.lowercase() else currentPatterns
                processed.split(Regex("\\s+")).filter { it.isNotEmpty() }
            } else {
                emptyList()
            }
        patternCache = PatternCache(currentPatterns, currentCaseInsensitive, newPatterns)
        return newPatterns
    }

    private fun MutableCollection<AbstractTreeNode<*>>.match() =
        PerformanceMonitor.measureTime("match", "nodes=${this.size}") {
            // 使用缓存的预处理模式
            val patterns = getProcessedPatterns()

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

    private fun refreshProjectView() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            projectView.currentProjectViewPane?.updateFromRoot(true)
        }
    }

    private fun debouncedRefreshProjectView() {
        debounceTaskRef.getAndSet(
            scheduler.schedule({ refreshProjectView() }, debounceDelayMs, TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    private fun isIgnoredFile(node: AbstractTreeNode<*>): Boolean {
        return when (node) {
            is ProjectViewNode -> {
                val file = node.virtualFile
                (file?.let { ignoreRegistry.isIgnored(it) } ?: false) ||
                    node.fileStatus == FileStatus.IGNORED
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
