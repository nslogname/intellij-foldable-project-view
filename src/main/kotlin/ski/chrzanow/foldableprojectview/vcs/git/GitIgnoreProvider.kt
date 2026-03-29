package ski.chrzanow.foldableprojectview.vcs.git

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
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
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GitIgnoreProvider(private val project: Project) : VcsIgnoreProvider {
    override val id = "git"
    override val displayName = "Git (.gitignore)"

    companion object {
        private val LOG = Logger.getInstance(GitIgnoreProvider::class.java)
    }

    // gitignorePath: 相对于项目根的目录路径；depth: 路径深度，用于排序（浅层规则先匹配）
    private data class GitignoreEntry(val gitignorePath: String, val depth: Int, val rules: List<GitIgnoreRule>)

    private val gitignoreRules = ConcurrentHashMap<VirtualFile, GitignoreEntry>()

    @Volatile private var sortedGitignoreEntries: List<GitignoreEntry> = emptyList()

    @Volatile private var gitInfoExcludeRules: List<GitIgnoreRule> = emptyList()

    @Volatile private var globalGitignoreRules: List<GitIgnoreRule> = emptyList()
    private val ignoredPathsCache = LRUCache<String, Boolean>(maxSize = 5000)

    @Volatile private var fileListenerConnection: MessageBusConnection? = null
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val debounceTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val debounceDelayMs = 300L

    @Volatile private var disposed = false

    // isAvailable() 结果只依赖 .git 目录是否存在，项目生命周期内不变，缓存一次
    @Volatile private var available: Boolean? = null

    // git 仓库根目录，可能是 project.basePath 的父级（项目为子目录时）
    @Volatile private var gitRoot: File? = null

    init {
        setupFileListener()
        // findGitRoot 和所有文件 I/O 全部放到后台线程，避免阻塞 EDT（尤其在网络磁盘场景）。
        // available 在后台完成前为 null，isAvailable() 返回 false；
        // notifyChanged() 完成后触发视图刷新，届时 available 已确定。
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                gitRoot = project.basePath?.let { findGitRoot(File(it)) }
                available = gitRoot != null
                loadAllGitignoreFiles()
                loadGitInfoExclude()
                loadGlobalGitignore()
                ignoredPathsCache.clear()
            } catch (e: Exception) {
                LOG.warn("Failed to load gitignore files for project: ${project.name}", e)
            } finally {
                // 无论加载是否成功都发送通知，确保 IgnoreRulesChangedListener 触发并触发视图刷新
                notifyChanged()
            }
        }
    }

    // available 在后台初始化完成前为 null，此时返回 false（规则尚未加载）
    override fun isAvailable(): Boolean = available == true

    /**
     * 从 startDir 向上逐级查找包含 .git 目录的祖先目录（与 git 命令行行为一致）。
     */
    private fun findGitRoot(startDir: File): File? {
        var dir: File? = startDir
        while (dir != null) {
            if (File(dir, ".git").exists()) return dir
            dir = dir.parentFile
        }
        return null
    }

    override fun isIgnored(file: VirtualFile): Boolean {
        if (disposed || project.isDisposed) return false
        return PerformanceMonitor.measureTime("GitIgnoreProvider.isIgnored") {
            val relativePath = PathUtils.getRelativePath(file, project) ?: return@measureTime false
            ignoredPathsCache.get(relativePath)?.let {
                PerformanceMonitor.incrementCounter("gitignore.cache.hit")
                return@measureTime it
            }
            PerformanceMonitor.incrementCounter("gitignore.cache.miss")
            val ignored = checkIgnoreRules(file, relativePath)
            ignoredPathsCache.put(relativePath, ignored)
            ignored
        }
    }

    override fun reindex() {
        AppExecutorUtil.getAppExecutorService().execute {
            loadAllGitignoreFiles()
            loadGitInfoExclude()
            loadGlobalGitignore()
            // 规则加载完成后统一清除缓存，确保使用最新规则重新计算
            ignoredPathsCache.clear()
            notifyChanged()
        }
    }

    override fun dispose() {
        PerformanceMonitor.measureTime("GitIgnoreProvider.dispose") {
            disposed = true
            debounceTaskRef.getAndSet(null)?.cancel(false)
            fileListenerConnection?.disconnect()
            fileListenerConnection = null
            ignoredPathsCache.clear()
            gitignoreRules.clear()
            sortedGitignoreEntries = emptyList()
            gitInfoExcludeRules = emptyList()
            globalGitignoreRules = emptyList()
            LOG.info("GitIgnoreProvider disposed for project: ${project.name}")
        }
    }

    private fun notifyChanged() {
        if (disposed || project.isDisposed) return
        project.messageBus
            .syncPublisher(IgnoreRulesChangedListener.TOPIC)
            .onIgnoreRulesChanged()
    }

    private fun setupFileListener() {
        // 将 this 作为父 Disposable，确保 connection 随 provider 自动清理，防止泄漏
        fileListenerConnection = project.messageBus.connect(this)
        fileListenerConnection?.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val gitignoreChanged = events.any { it.file?.name == ".gitignore" }
                    if (gitignoreChanged) {
                        handleGitignoreChange(events)
                    }
                }
            },
        )
    }

    private fun handleGitignoreChange(events: List<VFileEvent>) {
        if (disposed) return
        debounceTaskRef.getAndSet(
            scheduler.schedule({ processGitignoreChanges(events) }, debounceDelayMs, TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    private fun processGitignoreChanges(events: List<VFileEvent>) {
        PerformanceMonitor.measureTime("processGitignoreChanges", "events=${events.size}") {
            val projectBasePath = project.basePath ?: return@measureTime
            val projectPath = File(projectBasePath).toPath()
            val rootPath = gitRoot?.toPath()
            events.mapNotNull { it.file }
                .filter { it.name == ".gitignore" }
                .forEach { vf ->
                    val parentPath = vf.parent?.let { File(it.path).toPath() }
                    // 父目录的 .gitignore（位于 project root 外部但在 git root 内）使用负深度加载
                    if (parentPath != null && rootPath != null && !parentPath.startsWith(projectPath)) {
                        val depthOffset = -(projectPath.nameCount - parentPath.nameCount)
                        loadGitignoreFileWithDepth(vf, depthOffset)
                    } else {
                        loadGitignoreFile(vf)
                    }
                }
            rebuildSortedEntries()
            ignoredPathsCache.clear()
            notifyChanged()
        }
    }

    private fun loadAllGitignoreFiles() {
        val projectBasePath = project.basePath ?: return
        val projectDir =
            VirtualFileManager.getInstance().findFileByUrl("file://$projectBasePath") ?: return
        val gitignoreFiles = mutableListOf<VirtualFile>()
        findGitignoreFiles(projectDir) { gitignoreFiles.add(it) }
        gitignoreFiles.forEach { loadGitignoreFile(it) }
        loadParentDirectoryGitignoreFiles(projectBasePath)
        rebuildSortedEntries()
    }

    /**
     * 加载位于 project root 与 git root 之间的父目录的 .gitignore 文件。
     * 这些文件的规则对项目内所有文件生效，使用 depth=-N 确保被项目内层规则正确覆盖。
     */
    private fun loadParentDirectoryGitignoreFiles(projectBasePath: String) {
        val root = gitRoot ?: return
        val rootPath = root.toPath()
        val projectPath = File(projectBasePath).toPath()
        if (rootPath == projectPath) return
        var dir = File(projectBasePath).parentFile ?: return
        var depthOffset = -1
        while (dir.toPath().startsWith(rootPath)) {
            val gitignoreFile = File(dir, ".gitignore")
            if (gitignoreFile.exists()) {
                val vf = VirtualFileManager.getInstance().findFileByUrl("file://${gitignoreFile.absolutePath}")
                if (vf != null) {
                    loadGitignoreFileWithDepth(vf, depthOffset)
                }
            }
            if (dir.toPath() == rootPath) break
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

    private fun loadGitignoreFile(gitignoreFile: VirtualFile) {
        try {
            val content =
                ApplicationManager.getApplication().runReadAction(
                    Computable {
                        String(gitignoreFile.contentsToByteArray(), Charsets.UTF_8)
                    },
                )
            val rules = parseGitignoreContent(content)
            val gitignorePath = PathUtils.getRelativePath(gitignoreFile.parent ?: return, project) ?: ""
            val depth = gitignorePath.count { it == '/' } + if (gitignorePath.isEmpty()) 0 else 1
            gitignoreRules[gitignoreFile] = GitignoreEntry(gitignorePath, depth, rules)
            LOG.debug("Loaded .gitignore with ${rules.size} rules: ${gitignoreFile.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to load .gitignore file: ${gitignoreFile.path}", e)
        }
    }

    /**
     * 加载父目录的 .gitignore，使用显式的负深度（浅于项目根），
     * 确保父目录规则先匹配、被项目内层规则正确覆盖。
     */
    private fun loadGitignoreFileWithDepth(
        gitignoreFile: VirtualFile,
        depth: Int,
    ) {
        try {
            val content =
                ApplicationManager.getApplication().runReadAction(
                    Computable {
                        String(gitignoreFile.contentsToByteArray(), Charsets.UTF_8)
                    },
                )
            val rules = parseGitignoreContent(content)
            // 父目录的规则对所有项目文件生效，gitignorePath 置空以跳过路径前缀过滤
            gitignoreRules[gitignoreFile] = GitignoreEntry("", depth, rules)
            LOG.debug("Loaded parent .gitignore (depth=$depth) with ${rules.size} rules: ${gitignoreFile.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to load parent .gitignore file: ${gitignoreFile.path}", e)
        }
    }

    private fun rebuildSortedEntries() {
        sortedGitignoreEntries = gitignoreRules.values.sortedBy { it.depth }
    }

    private fun parseGitignoreContent(content: String): List<GitIgnoreRule> =
        content.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { GitIgnoreRule.parse(it) }

    private fun loadGitInfoExclude() {
        try {
            val gitRootPath = gitRoot?.absolutePath ?: project.basePath ?: return
            val excludeFile =
                VirtualFileManager.getInstance()
                    .findFileByUrl("file://$gitRootPath/.git/info/exclude")
            if (excludeFile != null && excludeFile.exists() && !excludeFile.isDirectory) {
                val content =
                    ApplicationManager.getApplication().runReadAction(
                        Computable {
                            String(excludeFile.contentsToByteArray(), Charsets.UTF_8)
                        },
                    )
                gitInfoExcludeRules = parseGitignoreContent(content)
                LOG.info("Loaded .git/info/exclude with ${gitInfoExcludeRules.size} rules")
            }
        } catch (e: Exception) {
            LOG.warn("Failed to load .git/info/exclude", e)
        }
    }

    private fun loadGlobalGitignore() {
        try {
            val globalGitignorePath = findGlobalGitignorePath() ?: return
            val globalFile =
                VirtualFileManager.getInstance().findFileByUrl("file://$globalGitignorePath")
            if (globalFile != null && globalFile.exists() && !globalFile.isDirectory) {
                val content =
                    ApplicationManager.getApplication().runReadAction(
                        Computable {
                            String(globalFile.contentsToByteArray(), Charsets.UTF_8)
                        },
                    )
                globalGitignoreRules = parseGitignoreContent(content)
                LOG.info(
                    "Loaded global gitignore with ${globalGitignoreRules.size} rules: $globalGitignorePath",
                )
            }
        } catch (e: Exception) {
            LOG.warn("Failed to load global gitignore", e)
        }
    }

    private fun findGlobalGitignorePath(): String? {
        return try {
            val homeDir = System.getProperty("user.home") ?: return null
            getGitConfigExcludesFile()
                ?: "$homeDir/.config/git/ignore".takeIf { File(it).exists() }
                ?: "$homeDir/.gitignore_global".takeIf { File(it).exists() }
        } catch (e: Exception) {
            LOG.debug("Failed to find global gitignore path", e)
            null
        }
    }

    private fun getGitConfigExcludesFile(): String? {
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
                val homeDir = System.getProperty("user.home")
                if (output.startsWith("~")) output.replaceFirst("~", homeDir) else output
            } else {
                null
            }
        } catch (e: Exception) {
            LOG.debug("Failed to read git config core.excludesfile", e)
            null
        }
    }

    private fun checkIgnoreRules(
        file: VirtualFile,
        relativePath: String,
    ): Boolean {
        var lastMatchResult: Boolean? = null

        // git 忽略规则优先级从低到高（last-match-wins）：
        // 1. 全局 gitignore（core.excludesFile / ~/.config/git/ignore）
        // 2. $GIT_DIR/info/exclude
        // 3. 目录级 .gitignore（浅层 → 深层，越深优先级越高）
        for (rule in globalGitignoreRules) {
            if (rule.matches(file, relativePath, "")) {
                lastMatchResult = !rule.isNegation
            }
        }

        // info/exclude 优先级低于目录级 .gitignore，在 .gitignore 之前应用
        for (rule in gitInfoExcludeRules) {
            if (rule.matches(file, relativePath, "")) {
                lastMatchResult = !rule.isNegation
            }
        }

        // sortedGitignoreEntries 已按 depth 升序排列，深层规则后匹配，自然获得更高优先级
        for ((gitignorePath, _, rules) in sortedGitignoreEntries) {
            if (gitignorePath.isNotEmpty() && !relativePath.startsWith("$gitignorePath/")) continue
            for (rule in rules) {
                if (rule.matches(file, relativePath, gitignorePath)) {
                    lastMatchResult = !rule.isNegation
                }
            }
        }

        return lastMatchResult ?: false
    }
}
