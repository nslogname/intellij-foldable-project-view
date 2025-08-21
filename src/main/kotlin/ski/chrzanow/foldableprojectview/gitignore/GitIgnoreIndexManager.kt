package ski.chrzanow.foldableprojectview.gitignore

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.indexing.FileBasedIndex
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor
import java.util.ArrayDeque
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * GitIgnore 索引管理器
 * 负责解析 .gitignore 文件并管理项目索引的包含/排除状态
 */
@Service(Service.Level.PROJECT)
class GitIgnoreIndexManager(private val project: Project) : Disposable {
    companion object {
        private val LOG = Logger.getInstance(GitIgnoreIndexManager::class.java)

        fun getInstance(project: Project): GitIgnoreIndexManager {
            return project.getService(GitIgnoreIndexManager::class.java)
        }
    }

    // 缓存已解析的 .gitignore 规则
    private val gitignoreRules = ConcurrentHashMap<VirtualFile, List<GitIgnoreRule>>()

    // 使用 LRU 缓存文件忽略状态，避免内存无限增长
    private val ignoredPathsCache = LRUCache<String, Boolean>(maxSize = 5000)

    // 项目文件索引
    private val projectFileIndex: ProjectFileIndex by lazy {
        ProjectFileIndex.getInstance(project)
    }

    // 项目设置
    private val settings: FoldableProjectSettings by lazy {
        project.service<FoldableProjectSettings>()
    }

    // 文件监听器连接，用于清理
    private var fileListenerConnection: com.intellij.util.messages.MessageBusConnection? = null

    // 防抖机制
    private val debounceTimer = Timer("GitIgnoreDebounce", true)
    private var debounceTask: TimerTask? = null
    private val debounceDelayMs = 300L

    init {
        setupFileListener()
        loadAllGitignoreFiles()
        // 项目级服务会自动处理生命周期，无需手动注册Disposer
    }

    /**
     * 检查文件是否被 .gitignore 忽略
     */
    fun isIgnored(file: VirtualFile): Boolean {
        return PerformanceMonitor.measureTime("isIgnored", file.name) {
            val relativePath = PathUtils.getRelativePath(file, project) ?: return@measureTime false

            // 检查缓存
            ignoredPathsCache.get(relativePath)?.let {
                PerformanceMonitor.incrementCounter("gitignore.cache.hit")
                return@measureTime it
            }

            // 检查所有适用的 .gitignore 规则
            PerformanceMonitor.incrementCounter("gitignore.cache.miss")
            val ignored = checkIgnoreRules(file, relativePath)

            // 缓存结果
            ignoredPathsCache.put(relativePath, ignored)

            ignored
        }
    }

    /**
     * 批量重新索引文件
     * 优化版本：批量处理，减少单个文件操作开销
     */
    fun reindexFiles(files: Collection<VirtualFile>) {
        if (files.isEmpty()) return

        PerformanceMonitor.measureTime("reindexFiles", "count=${files.size}") {
            ApplicationManager.getApplication().runWriteAction {
                try {
                    // 批量清除缓存
                    val pathsToRemove =
                        files.mapNotNull { file ->
                            try {
                                PathUtils.getRelativePath(file, project)
                            } catch (e: Exception) {
                                LOG.warn("Failed to get relative path for: ${file.path}", e)
                                null
                            }
                        }

                    // 批量移除缓存项
                    pathsToRemove.forEach { path ->
                        ignoredPathsCache.remove(path)
                    }

                    // 批量重新索引
                    val validFiles = files.filter { it.isValid }
                    validFiles.forEach { file ->
                        FileBasedIndex.getInstance().requestReindex(file)
                    }

                    LOG.info("Batch reindexed ${validFiles.size} files (${pathsToRemove.size} cache entries cleared)")
                } catch (e: Exception) {
                    LOG.warn("Failed to batch reindex files", e)
                }
            }
        }
    }

    private fun setupFileListener() {
        // 使用服务本身作为Disposable，而不是project
        fileListenerConnection = project.messageBus.connect(this)
        fileListenerConnection?.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    val gitignoreChanged =
                        events.any { event ->
                            val file = event.file
                            file != null && file.name == ".gitignore"
                        }

                    if (gitignoreChanged) {
                        ApplicationManager.getApplication().invokeLater {
                            handleGitignoreChange(events)
                        }
                    }
                }
            },
        )
    }

    private fun handleGitignoreChange(events: List<VFileEvent>) {
        // 取消之前的防抖任务
        debounceTask?.cancel()

        // 创建新的防抖任务
        debounceTask =
            object : TimerTask() {
                override fun run() {
                    ApplicationManager.getApplication().invokeLater {
                        processGitignoreChanges(events)
                    }
                }
            }

        // 延迟执行，避免频繁更新
        debounceTimer.schedule(debounceTask, debounceDelayMs)
    }

    private fun processGitignoreChanges(events: List<VFileEvent>) {
        PerformanceMonitor.measureTime("processGitignoreChanges", "events=${events.size}") {
            val affectedFiles = mutableSetOf<VirtualFile>()

            events.forEach { event ->
                val file = event.file
                if (file != null && file.name == ".gitignore") {
                    // 重新加载这个 .gitignore 文件
                    loadGitignoreFile(file)

                    // 收集受影响的文件
                    val directory = file.parent
                    if (directory != null) {
                        collectAffectedFiles(directory, affectedFiles)
                    }
                }
            }

            // 重新索引受影响的文件（包含缓存清理）
            if (affectedFiles.isNotEmpty()) {
                reindexFiles(affectedFiles)
            }
        }
    }

    private fun loadAllGitignoreFiles() {
        val projectBasePath = project.basePath ?: return
        val projectDir =
            VirtualFileManager.getInstance().findFileByUrl("file://$projectBasePath")
                ?: return

        // 递归查找所有 .gitignore 文件
        findGitignoreFiles(projectDir) { gitignoreFile ->
            loadGitignoreFile(gitignoreFile)
        }
    }

    private fun findGitignoreFiles(
        directory: VirtualFile,
        callback: (VirtualFile) -> Unit,
    ) {
        directory.children?.forEach { child ->
            if (child.name == ".gitignore" && !child.isDirectory) {
                callback(child)
            } else if (child.isDirectory) {
                findGitignoreFiles(child, callback)
            }
        }
    }

    private fun loadGitignoreFile(gitignoreFile: VirtualFile) {
        try {
            val content = String(gitignoreFile.contentsToByteArray(), Charsets.UTF_8)
            val rules = parseGitignoreContent(content, gitignoreFile.parent)
            gitignoreRules[gitignoreFile] = rules

            LOG.info("Loaded .gitignore with ${rules.size} rules: ${gitignoreFile.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to load .gitignore file: ${gitignoreFile.path}", e)
        }
    }

    private fun parseGitignoreContent(
        content: String,
        baseDirectory: VirtualFile,
    ): List<GitIgnoreRule> {
        val rules = mutableListOf<GitIgnoreRule>()

        content.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val rule = GitIgnoreRule.parse(trimmed, baseDirectory)
                if (rule != null) {
                    rules.add(rule)
                }
            }
        }

        return rules
    }

    private fun checkIgnoreRules(
        file: VirtualFile,
        relativePath: String,
    ): Boolean {
        // 检查所有适用的 .gitignore 规则
        for (rules in gitignoreRules.values) {
            for (rule in rules) {
                if (rule.matches(file, relativePath)) {
                    return !rule.isNegation // 如果是否定规则，则不忽略
                }
            }
        }
        return false
    }

    /**
     * 实现 Disposable 接口，清理资源
     */
    override fun dispose() {
        PerformanceMonitor.measureTime("dispose") {
            // 取消防抖任务
            debounceTask?.cancel()
            debounceTimer.cancel()

            // 清理监听器连接
            fileListenerConnection?.disconnect()
            fileListenerConnection = null

            // 清理缓存
            ignoredPathsCache.clear()
            gitignoreRules.clear()

            // 打印性能统计
            PerformanceMonitor.printStats()
            PerformanceMonitor.resetCounters()

            LOG.info("GitIgnoreIndexManager disposed for project: ${project.name}")
        }
    }

    private fun collectAffectedFiles(
        directory: VirtualFile,
        result: MutableSet<VirtualFile>,
    ) {
        // 使用迭代而不是递归，避免深层目录结构导致栈溢出
        val directoriesToProcess = ArrayDeque<VirtualFile>()
        directoriesToProcess.add(directory)

        while (directoriesToProcess.isNotEmpty()) {
            val currentDir = directoriesToProcess.removeFirst()
            currentDir.children?.forEach { child ->
                result.add(child)
                if (child.isDirectory) {
                    directoriesToProcess.add(child)
                }
            }
        }
    }
}

/**
 * GitIgnore 规则类
 */
data class GitIgnoreRule(
    val pattern: String,
    val isNegation: Boolean,
    val isDirectory: Boolean,
    val baseDirectory: VirtualFile,
    private val regex: Pattern,
) {
    companion object {
        fun parse(
            line: String,
            baseDirectory: VirtualFile,
        ): GitIgnoreRule? {
            var pattern = line.trim()
            if (pattern.isEmpty()) return null

            val isNegation = pattern.startsWith("!")
            if (isNegation) {
                pattern = pattern.substring(1)
            }

            val isDirectory = pattern.endsWith("/")
            if (isDirectory) {
                pattern = pattern.dropLast(1)
            }

            val regex = convertToRegex(pattern)

            return GitIgnoreRule(pattern, isNegation, isDirectory, baseDirectory, regex)
        }

        private fun convertToRegex(pattern: String): Pattern {
            var regex =
                pattern
                    .replace(".", "\\.")
                    .replace("*", ".*")
                    .replace("?", ".")
                    .replace("[", "\\[")
                    .replace("]", "\\]")

            // 处理 ** 通配符
            regex = regex.replace("\\.\\*\\.\\*", ".*")

            // 如果不以 / 开头，则匹配任何位置
            regex =
                if (!regex.startsWith("/")) {
                    ".*$regex"
                } else {
                    regex.substring(1) // 移除开头的 /
                }

            // 添加结尾匹配
            regex = "^$regex$"

            return Pattern.compile(regex)
        }
    }

    fun matches(
        file: VirtualFile,
        relativePath: String,
    ): Boolean {
        // 如果规则指定了目录，但文件不是目录，则不匹配
        if (isDirectory && !file.isDirectory) {
            return false
        }

        return regex.matcher(relativePath).matches()
    }
}
