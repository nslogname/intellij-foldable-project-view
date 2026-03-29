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
import com.intellij.openapi.vcs.changes.ChangeListListener
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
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

    // claimedFiles 缓存：foldInAllDirectories=true 时，存储整个项目中被根折叠组"认领"的所有匹配 VirtualFile。
    // @Volatile 保证多线程可见。settings/VCS/VFS 变更时置 null，后台异步重建，重建完成后触发视图刷新。
    @Volatile
    private var claimedFiles: Set<VirtualFile>? = null

    // claimedPaths 与 claimedFiles 同步维护，避免每次 modify() 都重建 HashSet（I2 优化）
    @Volatile
    private var claimedPaths: Set<String>? = null

    // 防止后台重建任务重复派发
    @Volatile
    private var isRebuildScheduled = false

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
                            claimedFiles = null
                            claimedPaths = null
                            refreshProjectView()
                        }
                    },
                )
        } catch (_: Exception) {
            // Ignore errors during plugin reload
        }

        // FileStatusManager 不再用于判断 ignored 状态（VCS 刷新时状态不稳定）。
        // ignored 判断完全由 ignoreRegistry（自有 gitignore 解析器）负责，无需监听 VCS 状态变更。

        try {
            project.messageBus
                .connect(disposable)
                .subscribe(
                    IgnoreRulesChangedListener.TOPIC,
                    IgnoreRulesChangedListener {
                        if (settings.foldIgnoredFiles) {
                            claimedFiles = null
                            claimedPaths = null
                            refreshProjectView()
                        }
                    },
                )
        } catch (_: Exception) {
            // Ignore errors during plugin reload
        }

        try {
            // hasActiveProvider() 提前捕获：providers 列表由扩展点在启动时注册后不再变化，
            // isAvailable() 依赖 .git 目录存在性，会话期间通常稳定。若用户运行中添加 VCS 根，
            // 最多导致 needsIgnoredRefresh 多触发一次刷新，属于可接受的降级行为（不会漏刷新）。
            val hasActiveIgnoreProvider = ignoreRegistry.hasActiveProvider()
            ChangeListManager.getInstance(project).addChangeListListener(
                object : ChangeListListener {
                    override fun changeListUpdateDone() {
                        val needsUntrackedRefresh = settings.foldUntrackedFiles
                        // foldIgnoredFiles：仅在无专有 provider（非 Git）时才依赖 ChangeListManager
                        val needsIgnoredRefresh = settings.foldIgnoredFiles && !hasActiveIgnoreProvider
                        if (needsUntrackedRefresh || needsIgnoredRefresh) {
                            claimedFiles = null
                            claimedPaths = null
                            debouncedRefreshProjectView()
                        }
                    }
                },
                disposable,
            )
        } catch (_: Throwable) {
            // Ignore errors in headless or non-VCS environments
        }

        try {
            // 监听文件系统结构性变更（增/删/移动），使缓存失效并触发防抖刷新。
            // 不使用后台异步重建，避免在 VCS 刷新中途读取到临时状态覆盖正确缓存。
            ApplicationManager.getApplication().messageBus
                .connect(disposable)
                .subscribe(
                    VirtualFileManager.VFS_CHANGES,
                    object : BulkFileListener {
                        override fun after(events: List<VFileEvent>) {
                            val projectPath = project.basePath ?: return
                            val hasStructuralChange =
                                events.any { event ->
                                    event.path.startsWith("$projectPath/") && (
                                        event is VFileDeleteEvent ||
                                            event is VFileCreateEvent ||
                                            event is VFileMoveEvent
                                    )
                                }
                            if (hasStructuralChange) {
                                claimedFiles = null
                                claimedPaths = null
                                debouncedRefreshProjectView()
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
            if (project.isDefault) return@measureTime children
            when {
                !state.foldingEnabled -> children
                // 折叠组内部节点：short-circuit，不做任何处理（避免 suppression 影响组内展开）
                parent is FoldableProjectViewNode || parent is VirtualPathNode -> children
                parent !is PsiDirectoryNode -> children
                state.foldInAllDirectories -> {
                    val rootVf = parent.virtualFile ?: return@measureTime children
                    if (isModule(parent, project)) {
                        handleModuleRoot(rootVf, children, viewSettings, project)
                    } else {
                        suppressClaimedItems(children)
                    }
                }
                !isModule(parent, project) -> children
                else -> {
                    // foldInAllDirectories=false：保持原有行为，仅处理模块根直接子节点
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

                    // 检查是否为未被 git 追踪的文件
                    val untrackedFileMatches =
                        if (state.foldUntrackedFiles) {
                            isUntrackedFile(node).also { untracked ->
                                if (untracked) PerformanceMonitor.incrementCounter("match.untracked")
                            }
                        } else {
                            false
                        }

                    // 只要满足其中一个条件就折叠
                    nameMatches || ignoredFileMatches || untrackedFileMatches
                }
        }

    /**
     * foldInAllDirectories=true 且当前节点为模块根时：
     * 构建 claimedFiles，从直接子节点中移除已认领项，创建含路径层级的根折叠组。
     */
    private fun handleModuleRoot(
        rootVf: VirtualFile,
        children: MutableCollection<AbstractTreeNode<*>>,
        viewSettings: ViewSettings?,
        project: Project,
    ): Collection<AbstractTreeNode<*>> {
        val claimed = ensureClaimedFiles(rootVf)
        if (claimed.isEmpty() && state.hideEmptyGroups) return children
        // claimedPaths 与 claimedFiles 同步缓存，此处直接使用，避免每次重建 HashSet
        val paths = claimedPaths ?: emptySet()
        val remaining =
            children.filter { node ->
                (node as? ProjectViewNode<*>)?.virtualFile?.path !in paths
            }
        if (state.hideAllGroups) return remaining
        if (claimed.isEmpty()) return remaining
        return remaining + FoldableProjectViewNode(project, viewSettings, claimed, rootVf.path)
    }

    /**
     * foldInAllDirectories=true 且当前节点为非根子目录时：
     * 从子节点中移除已被根折叠组认领的项，不创建独立折叠组。
     */
    private fun suppressClaimedItems(
        children: MutableCollection<AbstractTreeNode<*>>,
    ): Collection<AbstractTreeNode<*>> {
        // claimedPaths 与 claimedFiles 同步，直接使用，避免每次 modify() 都重建 HashSet
        val paths = claimedPaths ?: return children
        if (paths.isEmpty()) return children
        return children.filter { node ->
            (node as? ProjectViewNode<*>)?.virtualFile?.path !in paths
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
                file?.let { ignoreRegistry.isIgnored(it) } ?: false
            }
            else -> false
        }
    }

    /**
     * 递归扫描 VirtualFile 树，收集所有匹配项到 result。
     * 找到匹配项后不再递归其子树（匹配目录展开后自然显示内容）。
     */
    private fun collectAllMatched(
        dir: VirtualFile,
        patterns: List<String>,
        result: MutableSet<VirtualFile>,
    ) {
        for (child in dir.children) {
            if (!child.isValid) continue
            val name = if (state.caseInsensitive) child.name.lowercase() else child.name
            val nameMatches = patterns.isNotEmpty() && patterns.any { matchesGlobPattern(it, name) }
            val ignoredMatches = state.foldIgnoredFiles && isIgnoredVirtualFile(child)
            val untrackedMatches = state.foldUntrackedFiles && isUntrackedVirtualFile(child)
            val canMatch = !child.isDirectory || state.foldDirectories
            if (canMatch && (nameMatches || ignoredMatches || untrackedMatches)) {
                result.add(child)
            } else if (child.isDirectory) {
                collectAllMatched(child, patterns, result)
            }
        }
    }

    // 仅使用自有 gitignore 解析器，不依赖 FileStatusManager。
    // FileStatusManager.getStatus() 在 VCS 刷新途中会短暂返回非 IGNORED 状态，
    // 导致每次 VCS 刷新后 claimedFiles 重建出不完整结果，引起文件闪烁展开。
    private fun isIgnoredVirtualFile(vf: VirtualFile): Boolean = ignoreRegistry.isIgnored(vf)

    private fun isUntrackedFile(node: AbstractTreeNode<*>): Boolean {
        if (node !is ProjectViewNode) return false
        val file = node.virtualFile ?: return false
        return isUntrackedVirtualFile(file)
    }

    private fun isUntrackedVirtualFile(vf: VirtualFile): Boolean =
        ChangeListManager.getInstance(project).isUnversioned(vf)

    /**
     * 返回 claimedFiles 缓存。缓存为空时在后台异步重建，本次调用立即返回空集（避免 EDT 阻塞）。
     * 重建完成后触发视图刷新，届时返回正确结果。
     */
    private fun ensureClaimedFiles(rootVf: VirtualFile): Set<VirtualFile> {
        claimedFiles?.let { return it }
        if (!isRebuildScheduled) {
            isRebuildScheduled = true
            AppExecutorUtil.getAppExecutorService().execute {
                try {
                    val result = linkedSetOf<VirtualFile>()
                    collectAllMatched(rootVf, getProcessedPatterns(), result)
                    // 仅在缓存仍为失效状态时写入，防止覆盖更新触发的新一轮失效
                    if (claimedFiles == null) {
                        claimedPaths = result.mapTo(hashSetOf()) { it.path }
                        claimedFiles = result
                        debouncedRefreshProjectView()
                    }
                } finally {
                    isRebuildScheduled = false
                }
            }
        }
        return emptySet()
    }

    private fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        return PathUtils.matchesGlobPattern(pattern, name)
    }
}
