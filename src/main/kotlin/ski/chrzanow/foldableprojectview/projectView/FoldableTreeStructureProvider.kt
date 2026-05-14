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
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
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
import ski.chrzanow.foldableprojectview.utils.taggedLogger
import ski.chrzanow.foldableprojectview.vcs.IgnoreProviderRegistry
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * IDE 扩展入口：plugin.xml 注册的 treeStructureProvider 实例。
 *
 * 仅接受单个 [Project] 参数（IntelliJ Platform 扩展约定），实际逻辑通过 Kotlin 接口委托
 * 完全交给 [FoldableTreeStructureProviderImpl]。
 *
 * 设置面板的预览路径需要自定义 disposable / 关闭监听器 / 自定义刷新回调，请直接使用 [FoldableTreeStructureProviderImpl]。
 */
class FoldableTreeStructureProvider(project: Project) :
    TreeStructureProvider by FoldableTreeStructureProviderImpl(project)

/**
 * 折叠树结构 Provider 的实际实现。
 *
 * 通过构造参数注入：
 * - [parentDisposable]：决定监听器和缓存的生命周期归属（生产路径=Project，预览路径=UI 控件）；
 * - [registerListeners]：预览路径置 false 以避免污染主项目视图；
 * - [refreshProjectViewAction]：预览路径替换为面板内自更新动作。
 */
class FoldableTreeStructureProviderImpl(
    private val project: Project,
    parentDisposable: Disposable = project,
    private val registerListeners: Boolean = true,
    private val refreshProjectViewAction: () -> Unit = {
        ProjectView.getInstance(project).currentProjectViewPane?.updateFromRoot(true)
    },
) : TreeStructureProvider {
    companion object {
        private val LOG = taggedLogger<FoldableTreeStructureProviderImpl>("tree")
    }

    private val settings: FoldableProjectSettings by lazy {
        project.service<FoldableProjectSettings>()
    }

    @Volatile
    private var previewState: FoldableProjectState? = null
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

    private data class ClaimedRoot(
        val files: Set<VirtualFile>,
        val paths: Set<String>,
    )

    private val claimedByRoot = ConcurrentHashMap<String, ClaimedRoot>()
    private val scheduledRootRebuilds = ConcurrentHashMap<String, Long>()
    private val claimedRebuildToken = AtomicLong(0)

    // 所有已认领路径的扁平集合，避免 suppressClaimedItems() 做 O(n×m) 嵌套迭代
    @Volatile
    private var allClaimedPaths: Set<String> = emptySet()

    // 模块根路径缓存，避免 isModule() 每次遍历所有模块。由 ModuleRootListener 失效。
    private val moduleRootPathsCache = ConcurrentHashMap<String, Boolean>()

    // ChangeListListener 去重快照：记录上次回调时"应被折叠的文件路径集合（按模块根分组）"。
    // 用于在每次 ChangeListManager 状态刷新后，判断折叠结果是否真正变化，避免无效刷新。
    private val lastFoldableSnapshot = AtomicReference<Map<String, Set<String>>>(emptyMap())

    @Volatile
    private var disposed = false

    // 防抖机制 - 使用 AtomicReference 保证 cancel-reschedule 原子性
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val debounceTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val debounceDelayMs = 500L

    // 内部Disposable用于管理资源。
    // 生产 provider 默认与 project 生命周期对齐，预览 provider 绑定设置 UI 生命周期。
    private val disposable =
        Disposable {
            disposed = true
            debounceTaskRef.getAndSet(null)?.cancel(false)
            LOG.info("Disposed for project '${project.name}'")
        }.also {
            Disposer.register(parentDisposable, it)
        }

    init {
        if (!project.isDefault && registerListeners) {
            setupListeners()
            LOG.info("Initialized for project '${project.name}', listeners attached")
        }
    }

    /**
     * 在 Throwable 安全保护下执行监听器订阅；失败仅记录日志，不影响其它监听器注册。
     */
    private inline fun safeSubscribe(
        label: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: Throwable) {
            LOG.warn("Failed to attach $label listener", e)
        }
    }

    private fun setupListeners() {
        safeSubscribe("FoldableProjectSettings") {
            project.messageBus.connect(disposable).subscribe(
                FoldableProjectSettingsListener.TOPIC,
                object : FoldableProjectSettingsListener {
                    override fun settingsChanged(settings: FoldableProjectSettings) {
                        invalidateClaimedFiles()
                        refreshProjectView()
                    }
                },
            )
        }

        safeSubscribe("ModuleRoot") {
            // 模块根变更时清除 isModule() 缓存
            project.messageBus.connect(disposable).subscribe(
                ModuleRootListener.TOPIC,
                object : ModuleRootListener {
                    override fun rootsChanged(event: ModuleRootEvent) {
                        moduleRootPathsCache.clear()
                    }
                },
            )
        }

        // FileStatusManager 不再用于判断 ignored 状态（VCS 刷新时状态不稳定）。
        // ignored 判断完全由 ignoreRegistry（自有 gitignore 解析器）负责，无需监听 VCS 状态变更。

        safeSubscribe("IgnoreRulesChanged") {
            project.messageBus.connect(disposable).subscribe(
                IgnoreRulesChangedListener.TOPIC,
                IgnoreRulesChangedListener {
                    if (settings.foldIgnoredFiles) {
                        invalidateClaimedFiles()
                        refreshProjectView()
                    }
                },
            )
        }

        safeSubscribe("ChangeList") {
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
                        if (!needsUntrackedRefresh && !needsIgnoredRefresh) return
                        // 去重：ChangeListManager 在每次文件保存后都会回调，但绝大多数场景下
                        // "应被折叠的文件集合"并未实际变化。先与上次快照比对，相同则跳过刷新，
                        // 避免无意义的整树重建带来的视觉闪动。
                        val snapshot = computeFoldableSnapshot()
                        val previous = lastFoldableSnapshot.getAndSet(snapshot)
                        if (snapshot == previous) return
                        invalidateClaimedFiles()
                        debouncedRefreshProjectView()
                    }
                },
                disposable,
            )
        }

        safeSubscribe("VFS_CHANGES") {
            // 监听文件系统结构性变更（增/删/移动），使缓存失效并触发防抖刷新。
            // 不使用后台异步重建，避免在 VCS 刷新中途读取到临时状态覆盖正确缓存。
            ApplicationManager.getApplication().messageBus.connect(disposable).subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        val projectPath = project.basePath ?: return
                        val prefix = "$projectPath/"
                        val hasStructuralChange =
                            events.any { event ->
                                if (event !is VFileDeleteEvent &&
                                    event !is VFileCreateEvent &&
                                    event !is VFileMoveEvent
                                ) {
                                    return@any false
                                }
                                val path = event.path
                                path.startsWith(prefix) && !isIrrelevantPath(path)
                            }
                        if (hasStructuralChange) {
                            invalidateClaimedFiles()
                            debouncedRefreshProjectView()
                        }
                    }
                },
            )
        }
    }

    /**
     * 过滤掉不会影响项目视图折叠结果、但会被 IDE 频繁触发的"噪声"事件路径：
     * - JetBrains safe-write 临时文件（___jb_tmp___ / ___jb_old___）：每次保存都会产生 create+delete 事件对
     * - `.idea/` 工作区元数据：编辑期间频繁变动（workspace.xml 等），不影响源码树折叠
     * - `.git/` 内部目录：VCS 操作产生的对象/索引变动，不影响项目视图节点
     *
     * 不过滤项目根下的 `.gitignore` 文件本身——其变更由 [IgnoreRulesChangedListener] 独立处理。
     */
    private fun isIrrelevantPath(path: String): Boolean {
        val name = path.substringAfterLast('/')
        if (name.startsWith("___jb_tmp___") || name.startsWith("___jb_old___")) {
            return true
        }
        val basePath = project.basePath ?: return false
        return path.startsWith("$basePath/.idea/") || path.startsWith("$basePath/.git/")
    }

    /**
     * 计算"当前所有模块根的直接子节点中，应被折叠的项的路径集合"快照。
     *
     * 仅复用 [filterFoldableNodes] 的判定语义（按 pattern / ignored / untracked 任一命中），
     * 直接在 [VirtualFile] 层面计算以避免依赖 AbstractTreeNode 上下文（ChangeListListener 回调
     * 在后台线程触发，没有 IDE 提供的节点视图）。
     *
     * 用作 ChangeListListener 回调的去重依据：仅当结果与上次快照不同才触发刷新。
     */
    private fun computeFoldableSnapshot(): Map<String, Set<String>> {
        if (project.isDisposed || disposed) return emptyMap()
        return try {
            ApplicationManager.getApplication().runReadAction(
                com.intellij.openapi.util.Computable {
                    val patterns = getProcessedPatterns()
                    val moduleRoots =
                        ModuleManager.getInstance(project).modules
                            .asSequence()
                            .flatMap { ModuleRootManager.getInstance(it).contentRoots.asSequence() }
                            .filter { it.isValid && it.isDirectory }
                            .distinctBy { it.path }
                            .toList()
                    moduleRoots.associate { root ->
                        root.path to collectFoldablePathsAtRoot(root, patterns)
                    }
                },
            )
        } catch (e: Throwable) {
            LOG.debug("computeFoldableSnapshot failed", e)
            emptyMap()
        }
    }

    private fun collectFoldablePathsAtRoot(
        root: VirtualFile,
        patterns: List<String>,
    ): Set<String> {
        val result = hashSetOf<String>()
        for (child in root.children) {
            if (!child.isValid) continue
            if (child.isDirectory && !state.foldDirectories) continue
            val name = if (state.caseInsensitive) child.name.lowercase() else child.name
            val nameMatches = patterns.isNotEmpty() && patterns.any { matchesGlobPattern(it, name) }
            val ignoredMatches = state.foldIgnoredFiles && isIgnoredVirtualFile(child)
            val untrackedMatches = state.foldUntrackedFiles && isUntrackedVirtualFile(child)
            if (nameMatches || ignoredMatches || untrackedMatches) {
                result.add(child.path)
            }
        }
        return result
    }

    override fun modify(
        parent: AbstractTreeNode<*>,
        children: MutableCollection<AbstractTreeNode<*>>,
        viewSettings: ViewSettings?,
    ): Collection<AbstractTreeNode<*>> {
        return PerformanceMonitor.measureTime("modify", { "children=${children.size}" }) {
            val parentProject = parent.project ?: return@measureTime children
            if (parentProject.isDefault) return@measureTime children
            when {
                !state.foldingEnabled -> children
                // 折叠组内部节点：short-circuit，不做任何处理（避免 suppression 影响组内展开）
                parent is FoldableProjectViewNode || parent is VirtualPathNode -> children
                parent !is PsiDirectoryNode -> children
                state.foldInAllDirectories -> {
                    val rootVf = parent.virtualFile ?: return@measureTime children
                    if (isModule(parent)) {
                        handleModuleRoot(rootVf, children, viewSettings, parentProject)
                    } else {
                        suppressClaimedItems(children)
                    }
                }
                !isModule(parent) -> children
                else -> {
                    // foldInAllDirectories=false：保持原有行为，仅处理模块根直接子节点
                    val matched = filterFoldableNodes(children).toSet()
                    when {
                        state.hideAllGroups -> children - matched
                        state.hideEmptyGroups && matched.isEmpty() -> children
                        else -> children - matched + FoldableProjectViewNode(parentProject, viewSettings, matched)
                    }
                }
            }
        }
    }

    fun withState(state: FoldableProjectState) {
        previewState = state
    }

    private fun isModule(node: PsiDirectoryNode): Boolean {
        val virtualFile = node.virtualFile ?: return false
        val path = virtualFile.path
        // FoldableTreeStructureProvider 是项目级实例，moduleRootPathsCache 隐含项目作用域，
        // 故此处直接使用类字段 project，无需外部传入。
        return moduleRootPathsCache.computeIfAbsent(path) { p ->
            p == project.basePath ||
                ModuleManager.getInstance(project).modules.any { module ->
                    ModuleRootManager.getInstance(module).contentRoots.any { root -> root.path == p }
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

    private fun invalidateClaimedFiles() {
        claimedRebuildToken.incrementAndGet()
        claimedByRoot.clear()
        scheduledRootRebuilds.clear()
        allClaimedPaths = emptySet()
    }

    /**
     * 从 children 中过滤出"应被折叠"的节点（按 pattern / ignored / untracked 三种条件之一匹配）。
     * 仅在 foldInAllDirectories=false 路径上调用，处理模块根直接子节点。
     *
     * 三个匹配条件用 short-circuit `||` 串联：一旦 pattern 命中即不再调用后续 VCS 查询，
     * 显著降低高频路径的计算量。
     */
    private fun filterFoldableNodes(children: Collection<AbstractTreeNode<*>>): List<AbstractTreeNode<*>> =
        PerformanceMonitor.measureTime("filterFoldableNodes", { "nodes=${children.size}" }) {
            val patterns = getProcessedPatterns()
            children
                .filter { it is PsiFileNode || (it is PsiDirectoryNode && state.foldDirectories) }
                .filter { node ->
                    matchesPattern(node, patterns) ||
                        (state.foldIgnoredFiles && isIgnoredNode(node)) ||
                        (state.foldUntrackedFiles && isUntrackedNode(node))
                }
        }

    /**
     * 检查节点名是否匹配任意 glob 模式。命中时累加计数器。
     */
    private fun matchesPattern(
        node: AbstractTreeNode<*>,
        patterns: List<String>,
    ): Boolean {
        if (patterns.isEmpty()) return false
        val rawName = (node as? ProjectViewNode<*>)?.virtualFile?.name ?: node.name ?: return false
        val targetName = if (state.caseInsensitive) rawName.lowercase() else rawName
        val matched = patterns.any { matchesGlobPattern(it, targetName) }
        if (matched) PerformanceMonitor.incrementCounter("match.pattern")
        return matched
    }

    /**
     * 通用辅助：从节点提取 VirtualFile 后委托给 check 谓词。
     * 统一了原先 isIgnoredFile / isUntrackedFile 两份风格不同的实现。
     */
    private inline fun checkVirtualFile(
        node: AbstractTreeNode<*>,
        check: (VirtualFile) -> Boolean,
    ): Boolean = (node as? ProjectViewNode<*>)?.virtualFile?.let(check) ?: false

    private fun isIgnoredNode(node: AbstractTreeNode<*>): Boolean {
        val ignored = checkVirtualFile(node) { ignoreRegistry.isIgnored(it) }
        if (ignored) PerformanceMonitor.incrementCounter("match.ignored")
        return ignored
    }

    private fun isUntrackedNode(node: AbstractTreeNode<*>): Boolean {
        val untracked = checkVirtualFile(node, ::isUntrackedVirtualFile)
        if (untracked) PerformanceMonitor.incrementCounter("match.untracked")
        return untracked
    }

    /**
     * foldInAllDirectories=true 且当前节点为模块根时：
     * 构建当前 root 的认领缓存，从直接子节点中移除已认领项，创建含路径层级的根折叠组。
     */
    private fun handleModuleRoot(
        rootVf: VirtualFile,
        children: MutableCollection<AbstractTreeNode<*>>,
        viewSettings: ViewSettings?,
        project: Project,
    ): Collection<AbstractTreeNode<*>> {
        val claimed = ensureClaimedFiles(rootVf)
        val files = claimed?.files.orEmpty()
        val paths = claimed?.paths.orEmpty()
        if (files.isEmpty() && state.hideEmptyGroups) return children
        val remaining =
            children.filter { node ->
                (node as? ProjectViewNode<*>)?.virtualFile?.path !in paths
            }
        if (state.hideAllGroups) return remaining
        if (files.isEmpty()) return remaining
        return remaining + FoldableProjectViewNode(project, viewSettings, files, rootVf.path)
    }

    /**
     * foldInAllDirectories=true 且当前节点为非根子目录时：
     * 从子节点中移除已被根折叠组认领的项，不创建独立折叠组。
     * 使用扁平的 allClaimedPaths 集合，避免 O(n×m) 嵌套迭代。
     */
    private fun suppressClaimedItems(
        children: MutableCollection<AbstractTreeNode<*>>,
    ): Collection<AbstractTreeNode<*>> {
        val claimed = allClaimedPaths
        if (claimed.isEmpty()) return children
        return children.filter { node ->
            val path = (node as? ProjectViewNode<*>)?.virtualFile?.path
            path == null || path !in claimed
        }
    }

    private fun refreshProjectView() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || disposed) return@invokeLater
            refreshProjectViewAction()
        }
    }

    private fun debouncedRefreshProjectView() {
        debounceTaskRef.getAndSet(
            scheduler.schedule({ refreshProjectView() }, debounceDelayMs, TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    /**
     * 迭代扫描 VirtualFile 树，收集所有匹配项到 result。
     * 找到匹配项后不再下钻其子树（匹配目录展开后自然显示内容）。
     * 使用显式队列代替递归，避免极深目录结构导致 StackOverflowError。
     */
    private fun collectAllMatched(
        root: VirtualFile,
        patterns: List<String>,
        result: MutableSet<VirtualFile>,
    ) {
        val queue = ArrayDeque<VirtualFile>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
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
                    queue.add(child)
                }
            }
        }
    }

    // 仅使用自有 gitignore 解析器，不依赖 FileStatusManager。
    // FileStatusManager.getStatus() 在 VCS 刷新途中会短暂返回非 IGNORED 状态，
    // 导致每次 VCS 刷新后认领缓存重建出不完整结果，引起文件闪烁展开。
    private fun isIgnoredVirtualFile(vf: VirtualFile): Boolean = ignoreRegistry.isIgnored(vf)

    private fun isUntrackedVirtualFile(vf: VirtualFile): Boolean =
        ChangeListManager.getInstance(project).isUnversioned(vf)

    /**
     * 返回当前 root 的认领缓存。缓存未就绪时在后台异步重建，本次调用立即返回 null（避免 EDT 阻塞）。
     * 重建完成后触发视图刷新，届时返回正确结果。
     */
    private fun ensureClaimedFiles(rootVf: VirtualFile): ClaimedRoot? {
        val rootPath = rootVf.path
        claimedByRoot[rootPath]?.let { return it }
        val rebuildToken = claimedRebuildToken.incrementAndGet()
        if (scheduledRootRebuilds.putIfAbsent(rootPath, rebuildToken) == null) {
            AppExecutorUtil.getAppExecutorService().execute {
                try {
                    val result = linkedSetOf<VirtualFile>()
                    collectAllMatched(rootVf, getProcessedPatterns(), result)
                    if (disposed || project.isDisposed) return@execute
                    if (scheduledRootRebuilds[rootPath] != rebuildToken) return@execute
                    // 此处是"缓存重建完成"的首次刷新，不走防抖（防抖会引入 500ms 延迟导致闪动）；
                    // 防抖仅用于 VFS/VCS 事件可能快速连续触发的外部监听器回调。
                    claimedByRoot[rootPath] =
                        ClaimedRoot(
                            files = result,
                            paths = result.mapTo(hashSetOf()) { it.path },
                        )
                    // 重建扁平路径集合，供 suppressClaimedItems() O(1) 查询
                    allClaimedPaths = claimedByRoot.values.flatMapTo(hashSetOf()) { it.paths }
                    if (LOG.isDebugEnabled) {
                        LOG.debug("Rebuilt claimed cache for root='$rootPath' with ${result.size} entries")
                    }
                    refreshProjectView()
                } finally {
                    scheduledRootRebuilds.remove(rootPath, rebuildToken)
                }
            }
        }
        return null
    }

    private fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        return PathUtils.matchesGlobPattern(pattern, name)
    }
}
