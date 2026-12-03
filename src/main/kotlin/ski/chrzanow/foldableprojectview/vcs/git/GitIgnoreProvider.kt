package ski.chrzanow.foldableprojectview.vcs.git

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.MessageBusConnection
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor
import ski.chrzanow.foldableprojectview.utils.taggedLogger
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class GitIgnoreProvider(private val project: Project) : VcsIgnoreProvider {
    override val id = "git"
    override val displayName = "Git (.gitignore)"

    companion object {
        private val LOG = taggedLogger<GitIgnoreProvider>("gitignore")
    }

    // gitignorePath: 相对于 Git 工作树根的目录路径；depth: 路径深度，用于排序（浅层规则先匹配）
    private data class GitignoreEntry(val gitignorePath: String, val depth: Int, val rules: List<GitIgnoreRule>)

    private data class GlobalGitignoreRules(val path: String?, val rules: List<GitIgnoreRule>)

    private data class IgnoreRulesSnapshot(
        val gitignoreEntries: List<GitignoreEntry>,
        val gitInfoExcludeRules: List<GitIgnoreRule>,
        val globalGitignoreRules: List<GitIgnoreRule>,
        val globalGitignorePath: String?,
        val version: Long,
    )

    @Volatile
    private var rulesSnapshot = IgnoreRulesSnapshot(emptyList(), emptyList(), emptyList(), null, 0L)
    private val ignoredPathsCache = LRUCache<String, Boolean>(maxSize = 5000)

    @Volatile private var fileListenerConnection: MessageBusConnection? = null
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val debounceTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val debounceDelayMs = 300L
    private val rulesRebuildToken = AtomicLong(0)
    private val rulesRebuildLock = Any()

    @Volatile private var disposed = false

    // isAvailable() 结果只依赖 .git 目录是否存在，项目生命周期内不变，缓存一次
    @Volatile private var available: Boolean? = null

    // git 仓库根目录，可能是 project.basePath 的父级（项目为子目录时）
    @Volatile private var gitRoot: File? = null

    // 用户主目录，整个会话固定不变，类初始化时缓存一次
    private val homeDir: String? = System.getProperty("user.home")

    // git config core.excludesfile 的结果在会话期间不变，只需执行一次 git 进程
    @Volatile private var cachedExcludesFile: String? = null

    @Volatile private var excludesFileChecked = false

    init {
        setupFileListener()
        // findGitRoot 和所有文件 I/O 全部放到后台线程，避免阻塞 EDT（尤其在网络磁盘场景）。
        // available 在后台完成前为 null，isAvailable() 返回 false；
        // notifyChanged() 完成后触发视图刷新，届时 available 已确定。
        AppExecutorUtil.getAppExecutorService().execute {
            var shouldNotify = false
            try {
                gitRoot = project.basePath?.let { findGitRoot(File(it)) }
                available = gitRoot != null
                if (available == true) {
                    LOG.info("Initialized for project '${project.name}', git root=${gitRoot?.absolutePath}")
                } else {
                    LOG.info("No .git found for project '${project.name}', provider stays unavailable")
                }
                val rebuildToken = rulesRebuildToken.incrementAndGet()
                shouldNotify = rebuildAllIgnoreRules(rebuildToken)
            } catch (e: Exception) {
                LOG.warn("Failed to initialize for project '${project.name}'", e)
            } finally {
                if (shouldNotify) {
                    notifyChanged()
                }
            }
        }
    }

    // available 在后台初始化完成前为 null，此时返回 false（规则尚未加载）
    override fun isAvailable(): Boolean = available == true

    /**
     * 从 startDir 向上逐级查找包含 .git 目录的祖先目录（与 git 命令行行为一致）。
     */
    private fun findGitRoot(startDir: File): File? =
        generateSequence(startDir) { it.parentFile }
            .firstOrNull { File(it, ".git").exists() }

    override fun isIgnored(file: VirtualFile): Boolean {
        if (disposed || project.isDisposed) return false
        return PerformanceMonitor.measureTime("GitIgnoreProvider.isIgnored") {
            val projectRelativePath = PathUtils.getRelativePath(file, project) ?: return@measureTime false
            val snapshot = rulesSnapshot
            // rebuildAllIgnoreRules() 在每次规则变更时都会 clear() 缓存，
            // 因此键无需带版本号；写回时再校验版本以避免脏写。
            val cacheKey = file.path
            ignoredPathsCache.get(cacheKey)?.let {
                PerformanceMonitor.incrementCounter("gitignore.cache.hit")
                return@measureTime it
            }
            PerformanceMonitor.incrementCounter("gitignore.cache.miss")
            val gitRootRelativePath = getGitRootRelativePath(file) ?: projectRelativePath
            val ignored = checkIgnoreRules(gitRootRelativePath, file.isDirectory, snapshot)
            if (rulesSnapshot.version == snapshot.version) {
                ignoredPathsCache.put(cacheKey, ignored)
            }
            ignored
        }
    }

    override fun reindex() {
        AppExecutorUtil.getAppExecutorService().execute {
            val rebuildToken = rulesRebuildToken.incrementAndGet()
            if (rebuildAllIgnoreRules(rebuildToken)) {
                notifyChanged()
            }
        }
    }

    override fun dispose() {
        disposed = true
        debounceTaskRef.getAndSet(null)?.cancel(false)
        fileListenerConnection?.disconnect()
        fileListenerConnection = null
        ignoredPathsCache.clear()
        rulesSnapshot =
            IgnoreRulesSnapshot(
                emptyList(),
                emptyList(),
                emptyList(),
                null,
                rulesSnapshot.version + 1,
            )
        LOG.info("GitIgnoreProvider disposed for project: ${project.name}")
    }

    private fun notifyChanged() {
        if (disposed || project.isDisposed) return
        project.messageBus
            .syncPublisher(IgnoreRulesChangedListener.TOPIC)
            .onIgnoreRulesChanged()
    }

    private fun setupFileListener() {
        // 将 this 作为父 Disposable，确保 connection 随 provider 自动清理，防止泄漏
        val connection = project.messageBus.connect(this)
        connection.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val gitignoreChanged =
                        events.any { event -> affectsIgnoreRules(event.path) }
                    if (gitignoreChanged) {
                        handleGitignoreChange(events)
                    }
                }
            },
        )
        fileListenerConnection = connection
    }

    private fun affectsIgnoreRules(path: String): Boolean {
        return isGitignorePath(path) ||
            isGitInfoExcludePath(path) ||
            isGlobalGitignorePath(path)
    }

    private fun isGitignorePath(path: String): Boolean {
        if (path.substringAfterLast('/') != ".gitignore") {
            return false
        }
        val rootPath = gitRoot?.absolutePath ?: project.basePath ?: return false
        return path == "$rootPath/.gitignore" || path.startsWith("$rootPath/")
    }

    private fun isGitInfoExcludePath(path: String): Boolean {
        val gitRootPath = gitRoot?.absolutePath ?: return false
        return path == "$gitRootPath/.git/info/exclude"
    }

    private fun isGlobalGitignorePath(path: String): Boolean {
        val snapshotPath = rulesSnapshot.globalGitignorePath
        if (snapshotPath != null && path == snapshotPath) {
            return true
        }
        val home = homeDir ?: return false
        return path == "$home/.config/git/ignore" || path == "$home/.gitignore_global"
    }

    private fun handleGitignoreChange(events: List<VFileEvent>) {
        if (disposed) return
        debounceTaskRef.getAndSet(
            scheduler.schedule({ processGitignoreChanges(events) }, debounceDelayMs, TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    private fun processGitignoreChanges(events: List<VFileEvent>) {
        PerformanceMonitor.measureTime("processGitignoreChanges", { "events=${events.size}" }) {
            val rebuildToken = rulesRebuildToken.incrementAndGet()
            if (rebuildAllIgnoreRules(rebuildToken)) {
                notifyChanged()
            }
        }
    }

    private fun rebuildAllIgnoreRules(rebuildToken: Long): Boolean {
        // 提前快速失败检查：避免无效 I/O
        if (disposed || project.isDisposed || rulesRebuildToken.get() != rebuildToken) {
            return false
        }
        // I/O 在锁外执行，避免阻塞其他可能的 rebuild 调用
        val gitignoreEntries = loadAllGitignoreFiles()
        val gitInfoRules = loadGitInfoExclude()
        val globalRules = loadGlobalGitignore()
        val newVersion: Long
        // 仅 snapshot 交换需要互斥，确保 (rulesSnapshot, ignoredPathsCache) 同步翻新
        synchronized(rulesRebuildLock) {
            if (disposed || project.isDisposed || rulesRebuildToken.get() != rebuildToken) {
                return false
            }
            newVersion = rulesSnapshot.version + 1
            rulesSnapshot =
                IgnoreRulesSnapshot(
                    gitignoreEntries,
                    gitInfoRules,
                    globalRules.rules,
                    globalRules.path,
                    newVersion,
                )
            ignoredPathsCache.clear()
        }
        // 首次重建（v1）升级到 INFO，便于在常规日志中确认插件已就绪；
        // 后续因 .gitignore 修改触发的重建保持 DEBUG，避免日志刷屏。
        val isFirstBuild = newVersion == 1L
        if (isFirstBuild || LOG.isDebugEnabled) {
            val totalRules =
                gitignoreEntries.sumOf { it.rules.size } +
                    gitInfoRules.size + globalRules.rules.size
            val summary =
                "v$newVersion: ${gitignoreEntries.size} .gitignore files, " +
                    "${gitInfoRules.size} info/exclude, ${globalRules.rules.size} global, total=$totalRules"
            if (isFirstBuild) {
                LOG.info("Initial rules loaded $summary")
            } else {
                LOG.debug("Rebuilt rules $summary")
            }
        }
        return true
    }

    private fun loadAllGitignoreFiles(): List<GitignoreEntry> {
        val projectBasePath = project.basePath ?: return emptyList()
        val projectDir =
            VirtualFileManager.getInstance().findFileByUrl("file://$projectBasePath") ?: return emptyList()
        val gitignoreRules = linkedMapOf<VirtualFile, GitignoreEntry>()
        findGitignoreFiles(projectDir) { loadGitignoreFile(it, gitignoreRules) }
        loadParentDirectoryGitignoreFiles(projectBasePath, gitignoreRules)
        return gitignoreRules.values.sortedBy { it.depth }
    }

    /**
     * 加载位于 project root 与 git root 之间的父目录的 .gitignore 文件。
     * 这些文件的规则对项目内所有文件生效，使用 depth=-N 确保被项目内层规则正确覆盖。
     */
    private fun loadParentDirectoryGitignoreFiles(
        projectBasePath: String,
        gitignoreRules: MutableMap<VirtualFile, GitignoreEntry>,
    ) {
        val root = gitRoot ?: return
        val rootPath = root.toPath()
        val projectPath = File(projectBasePath).toPath()
        if (rootPath == projectPath) {
            return
        }
        var dir = File(projectBasePath).parentFile ?: return
        var depthOffset = -1
        while (dir.toPath().startsWith(rootPath)) {
            val gitignoreFile = File(dir, ".gitignore")
            if (gitignoreFile.exists()) {
                val vf = VirtualFileManager.getInstance().findFileByUrl("file://${gitignoreFile.absolutePath}")
                if (vf != null) {
                    loadGitignoreFile(vf, gitignoreRules, depthOffset)
                }
            }
            if (dir.toPath() == rootPath) {
                break
            }
            dir = dir.parentFile ?: break
            depthOffset--
        }
    }

    private fun findGitignoreFiles(
        directory: VirtualFile,
        callback: (VirtualFile) -> Unit,
    ) {
        try {
            val fileIndex = ProjectFileIndex.getInstance(project)
            ApplicationManager.getApplication().runReadAction {
                fileIndex.iterateContentUnderDirectory(directory) { file ->
                    try {
                        if (file.name == ".gitignore" && !file.isDirectory) {
                            callback(file)
                        }
                        true
                    } catch (e: Exception) {
                        LOG.debug("Error processing file: ${file.path}", e)
                        true
                    }
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to find .gitignore files in directory: ${directory.path}", e)
        }
    }

    /**
     * 加载单个 .gitignore 文件并将其规则写入 gitignoreRules。
     * depthOverride 不为 null 时直接使用该深度值（用于父目录场景），
     * 为 null 时根据路径深度自动计算。
     */
    private fun loadGitignoreFile(
        gitignoreFile: VirtualFile,
        gitignoreRules: MutableMap<VirtualFile, GitignoreEntry>,
        depthOverride: Int? = null,
    ) {
        try {
            val content =
                ApplicationManager.getApplication().runReadAction(
                    Computable {
                        String(gitignoreFile.contentsToByteArray(), Charsets.UTF_8)
                    },
                )
            val rules = parseGitignoreContent(content)
            val gitignorePath = getGitRootRelativePath(gitignoreFile.parent ?: return) ?: ""
            val depth = depthOverride ?: (gitignorePath.count { it == '/' } + if (gitignorePath.isEmpty()) 0 else 1)
            gitignoreRules[gitignoreFile] = GitignoreEntry(gitignorePath, depth, rules)
            LOG.debug("Loaded .gitignore (depth=$depth) with ${rules.size} rules: ${gitignoreFile.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to load .gitignore file: ${gitignoreFile.path}", e)
        }
    }

    private fun getGitRootRelativePath(file: VirtualFile): String? {
        val rootPath = gitRoot?.absolutePath ?: return PathUtils.getRelativePath(file, project)
        return PathUtils.relativizePath(file.path, rootPath)
    }

    private fun parseGitignoreContent(content: String): List<GitIgnoreRule> =
        content.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { GitIgnoreRule.parse(it) }

    /**
     * 读取并解析单个 gitignore 类文件（.gitignore / info/exclude / 全局）。
     * 文件不存在 / 是目录 / 读取失败均返回空规则列表。
     */
    private fun readRulesFromVirtualFile(
        virtualFile: VirtualFile?,
        label: String,
    ): List<GitIgnoreRule> {
        if (virtualFile == null || !virtualFile.exists() || virtualFile.isDirectory) {
            return emptyList()
        }
        return try {
            val content =
                ApplicationManager.getApplication().runReadAction(
                    Computable {
                        String(virtualFile.contentsToByteArray(), Charsets.UTF_8)
                    },
                )
            val rules = parseGitignoreContent(content)
            LOG.info("Loaded $label with ${rules.size} rules: ${virtualFile.path}")
            rules
        } catch (e: Exception) {
            LOG.warn("Failed to load $label: ${virtualFile.path}", e)
            emptyList()
        }
    }

    private fun loadGitInfoExclude(): List<GitIgnoreRule> {
        val gitRootPath = gitRoot?.absolutePath ?: project.basePath ?: return emptyList()
        val excludeFile =
            VirtualFileManager.getInstance()
                .findFileByUrl("file://$gitRootPath/.git/info/exclude")
        return readRulesFromVirtualFile(excludeFile, ".git/info/exclude")
    }

    private fun loadGlobalGitignore(): GlobalGitignoreRules {
        val path = findGlobalGitignorePath() ?: return GlobalGitignoreRules(null, emptyList())
        val file = VirtualFileManager.getInstance().findFileByUrl("file://$path")
        return GlobalGitignoreRules(path, readRulesFromVirtualFile(file, "global gitignore"))
    }

    private fun findGlobalGitignorePath(): String? {
        return try {
            val home = homeDir ?: return null
            val xdgPath = "$home/.config/git/ignore".takeIf { File(it).exists() }
            val conventionPath = "$home/.gitignore_global".takeIf { File(it).exists() }
            // 决策表（避免无意义的 git config 进程开销，同时保证与 git 行为一致）：
            //   - 两文件都存在  → 必须查 git config 消歧（用户可能配了 core.excludesfile 指向其一）
            //   - 仅 XDG 存在   → 即 git 的默认行为，直接用
            //   - 仅约定文件存在 → 用户大概率显式配置了 core.excludesfile 指向它，直接用
            //   - 两文件都不存在 → 仍可能有自定义路径，回退到 git config
            when {
                xdgPath != null && conventionPath != null ->
                    getGitConfigExcludesFile() ?: xdgPath
                xdgPath != null -> xdgPath
                conventionPath != null -> conventionPath
                else -> getGitConfigExcludesFile()
            }
        } catch (e: Exception) {
            LOG.debug("Failed to find global gitignore path", e)
            null
        }
    }

    // git config core.excludesfile 仅在首次调用时 spawn 进程，结果永久缓存
    private fun getGitConfigExcludesFile(): String? {
        if (excludesFileChecked) return cachedExcludesFile
        synchronized(rulesRebuildLock) {
            if (excludesFileChecked) return cachedExcludesFile
            cachedExcludesFile = fetchGitConfigExcludesFile()
            excludesFileChecked = true
        }
        return cachedExcludesFile
    }

    private fun fetchGitConfigExcludesFile(): String? {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("git", "config", "--get", "core.excludesfile"))
            val outputFuture =
                AppExecutorUtil.getAppExecutorService().submit<String> {
                    process.inputStream.bufferedReader().readText().trim()
                }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                outputFuture.cancel(true)
                LOG.debug("git config timed out")
                return null
            }
            val output =
                try {
                    outputFuture.get(1, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    LOG.debug("Failed to read git config output", e)
                    return null
                }
            if (output.isNotEmpty()) {
                val home = homeDir
                if (output.startsWith("~") && home != null) output.replaceFirst("~", home) else output
            } else {
                null
            }
        } catch (e: Exception) {
            LOG.debug("Failed to read git config core.excludesfile", e)
            null
        }
    }

    private fun checkIgnoreRules(
        gitRootRelativePath: String,
        targetIsDirectory: Boolean,
        snapshot: IgnoreRulesSnapshot,
    ): Boolean {
        var lastMatchResult: Boolean? = null

        // git 忽略规则优先级从低到高（last-match-wins）：
        // 1. 全局 gitignore（core.excludesFile / ~/.config/git/ignore）
        // 2. $GIT_DIR/info/exclude
        // 3. 目录级 .gitignore（浅层 → 深层，越深优先级越高）
        for (rule in snapshot.globalGitignoreRules) {
            if (rule.matches(gitRootRelativePath, targetIsDirectory = targetIsDirectory)) {
                lastMatchResult = !rule.isNegation
            }
        }

        // info/exclude 优先级低于目录级 .gitignore，在 .gitignore 之前应用
        for (rule in snapshot.gitInfoExcludeRules) {
            if (rule.matches(gitRootRelativePath, targetIsDirectory = targetIsDirectory)) {
                lastMatchResult = !rule.isNegation
            }
        }

        // sortedGitignoreEntries 已按 depth 升序排列，深层规则后匹配，自然获得更高优先级
        for ((gitignorePath, _, rules) in snapshot.gitignoreEntries) {
            if (gitignorePath.isNotEmpty() && !gitRootRelativePath.startsWith("$gitignorePath/")) {
                continue
            }
            for (rule in rules) {
                if (rule.matches(gitRootRelativePath, gitignorePath, targetIsDirectory)) {
                    lastMatchResult = !rule.isNegation
                }
            }
        }

        return lastMatchResult ?: false
    }
}
