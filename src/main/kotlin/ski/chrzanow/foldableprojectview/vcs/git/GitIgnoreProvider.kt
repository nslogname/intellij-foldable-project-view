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

    init {
        setupFileListener()
        AppExecutorUtil.getAppExecutorService().execute {
            loadAllGitignoreFiles()
            loadGitInfoExclude()
            loadGlobalGitignore()
            ignoredPathsCache.clear()
            notifyChanged()
        }
    }

    override fun isAvailable(): Boolean =
        available ?: (project.basePath?.let { File("$it/.git").exists() } ?: false).also { available = it }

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
        ignoredPathsCache.clear()
        AppExecutorUtil.getAppExecutorService().execute {
            loadAllGitignoreFiles()
            loadGitInfoExclude()
            loadGlobalGitignore()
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
        fileListenerConnection = project.messageBus.connect()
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
            events.mapNotNull { it.file }
                .filter { it.name == ".gitignore" }
                .forEach { loadGitignoreFile(it) }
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
        rebuildSortedEntries()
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
            LOG.info("Loaded .gitignore with ${rules.size} rules: ${gitignoreFile.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to load .gitignore file: ${gitignoreFile.path}", e)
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
            val projectBasePath = project.basePath ?: return
            val excludeFile =
                VirtualFileManager.getInstance()
                    .findFileByUrl("file://$projectBasePath/.git/info/exclude")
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

        for (rule in globalGitignoreRules) {
            if (rule.matches(file, relativePath, "")) {
                lastMatchResult = !rule.isNegation
            }
        }

        for ((gitignorePath, _, rules) in sortedGitignoreEntries) {
            if (gitignorePath.isNotEmpty() && !relativePath.startsWith("$gitignorePath/")) continue
            for (rule in rules) {
                if (rule.matches(file, relativePath, gitignorePath)) {
                    lastMatchResult = !rule.isNegation
                }
            }
        }

        for (rule in gitInfoExcludeRules) {
            if (rule.matches(file, relativePath, "")) {
                lastMatchResult = !rule.isNegation
            }
        }

        return lastMatchResult ?: false
    }
}
