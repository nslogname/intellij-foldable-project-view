package ski.chrzanow.foldableprojectview.gitignore

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.ProjectScope
import com.intellij.util.indexing.FileBasedIndex
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.PathUtils
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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

    // 使用线程安全的回调列表
    private val changeCallbacks = CopyOnWriteArrayList<() -> Unit>()

    // 文件监听器连接，用于清理
    private var fileListenerConnection: com.intellij.util.messages.MessageBusConnection? = null
    
    init {
        setupFileListener()
        loadAllGitignoreFiles()
        // 注册为可释放资源
        Disposer.register(project, this)
    }
    
    /**
     * 添加变化回调
     */
    fun addChangeCallback(callback: () -> Unit) {
        changeCallbacks.add(callback)
    }
    
    /**
     * 检查文件是否被 .gitignore 忽略
     */
    fun isIgnored(file: VirtualFile): Boolean {
        val relativePath = PathUtils.getRelativePath(file, project) ?: return false

        // 检查缓存
        ignoredPathsCache.get(relativePath)?.let { return it }

        // 检查所有适用的 .gitignore 规则
        val ignored = checkIgnoreRules(file, relativePath)

        // 缓存结果
        ignoredPathsCache.put(relativePath, ignored)

        return ignored
    }
    
    /**
     * 检查文件是否被 .gitignore 忽略（通过路径）
     */
    fun isIgnored(relativePath: String): Boolean {
        // 检查缓存
        ignoredPathsCache.get(relativePath)?.let { return it }

        val projectBasePath = project.basePath ?: return false
        val file = VirtualFileManager.getInstance().findFileByUrl("file://$projectBasePath/$relativePath")
            ?: return false
        
        return isIgnored(file)
    }
    
    /**
     * 强制重新索引指定文件
     */
    fun reindexFile(file: VirtualFile) {
        ApplicationManager.getApplication().runWriteAction {
            try {
                // 清除缓存
                val relativePath = PathUtils.getRelativePath(file, project)
                if (relativePath != null) {
                    ignoredPathsCache.remove(relativePath)
                }

                // 触发重新索引
                FileBasedIndex.getInstance().requestReindex(file)

                LOG.info("Reindexed file: ${file.path}")
            } catch (e: Exception) {
                LOG.warn("Failed to reindex file: ${file.path}", e)
            }
        }
    }
    
    /**
     * 批量重新索引文件
     */
    fun reindexFiles(files: Collection<VirtualFile>) {
        ApplicationManager.getApplication().runWriteAction {
            files.forEach { file ->
                try {
                    val relativePath = PathUtils.getRelativePath(file, project)
                    if (relativePath != null) {
                        ignoredPathsCache.remove(relativePath)
                    }
                    FileBasedIndex.getInstance().requestReindex(file)
                } catch (e: Exception) {
                    LOG.warn("Failed to reindex file: ${file.path}", e)
                }
            }
            LOG.info("Reindexed ${files.size} files")
        }
    }
    
    /**
     * 获取所有被忽略的文件
     */
    fun getAllIgnoredFiles(): Set<VirtualFile> {
        val ignoredFiles = mutableSetOf<VirtualFile>()
        val projectBasePath = project.basePath ?: return ignoredFiles
        
        projectFileIndex.iterateContent { file ->
            if (isIgnored(file)) {
                ignoredFiles.add(file)
            }
            true
        }
        
        return ignoredFiles
    }
    
    /**
     * 清除所有缓存并重新加载
     */
    fun refresh() {
        ignoredPathsCache.clear()
        gitignoreRules.clear()
        loadAllGitignoreFiles()
        notifyCallbacks()
    }
    
    private fun setupFileListener() {
        fileListenerConnection = project.messageBus.connect(project)
        fileListenerConnection?.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val gitignoreChanged = events.any { event ->
                    val file = event.file
                    file != null && file.name == ".gitignore"
                }

                if (gitignoreChanged) {
                    ApplicationManager.getApplication().invokeLater {
                        handleGitignoreChange(events)
                    }
                }
            }
        })
    }
    
    private fun handleGitignoreChange(events: List<VFileEvent>) {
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

        // 清理缓存中受影响的路径
        clearAffectedCache(affectedFiles)

        // 重新索引受影响的文件
        if (affectedFiles.isNotEmpty()) {
            reindexFiles(affectedFiles)
            notifyCallbacks()
        }
    }
    
    private fun loadAllGitignoreFiles() {
        val projectBasePath = project.basePath ?: return
        val projectDir = VirtualFileManager.getInstance().findFileByUrl("file://$projectBasePath")
            ?: return
        
        // 递归查找所有 .gitignore 文件
        findGitignoreFiles(projectDir) { gitignoreFile ->
            loadGitignoreFile(gitignoreFile)
        }
    }
    
    private fun findGitignoreFiles(directory: VirtualFile, callback: (VirtualFile) -> Unit) {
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
    
    private fun parseGitignoreContent(content: String, baseDirectory: VirtualFile): List<GitIgnoreRule> {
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
    
    private fun checkIgnoreRules(file: VirtualFile, relativePath: String): Boolean {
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
     * 清理受影响文件的缓存
     */
    private fun clearAffectedCache(affectedFiles: Set<VirtualFile>) {
        affectedFiles.forEach { file ->
            val relativePath = PathUtils.getRelativePath(file, project)
            if (relativePath != null) {
                ignoredPathsCache.remove(relativePath)
            }
        }
    }

    /**
     * 实现 Disposable 接口，清理资源
     */
    override fun dispose() {
        // 清理监听器连接
        fileListenerConnection?.disconnect()
        fileListenerConnection = null

        // 清理缓存
        ignoredPathsCache.clear()
        gitignoreRules.clear()

        // 清理回调列表
        changeCallbacks.clear()

        LOG.info("GitIgnoreIndexManager disposed for project: ${project.name}")
    }
    
    private fun collectAffectedFiles(directory: VirtualFile, result: MutableSet<VirtualFile>) {
        directory.children?.forEach { child ->
            result.add(child)
            if (child.isDirectory) {
                collectAffectedFiles(child, result)
            }
        }
    }
    
    private fun notifyCallbacks() {
        changeCallbacks.forEach { callback ->
            try {
                callback()
            } catch (e: Exception) {
                LOG.warn("Error in change callback", e)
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
    private val regex: Pattern
) {
    companion object {
        fun parse(line: String, baseDirectory: VirtualFile): GitIgnoreRule? {
            var pattern = line.trim()
            if (pattern.isEmpty()) return null
            
            val isNegation = pattern.startsWith("!")
            if (isNegation) {
                pattern = pattern.substring(1)
            }
            
            val isDirectory = pattern.endsWith("/")
            if (isDirectory) {
                pattern = pattern.substring(0, pattern.length - 1)
            }
            
            val regex = convertToRegex(pattern)
            
            return GitIgnoreRule(pattern, isNegation, isDirectory, baseDirectory, regex)
        }
        
        private fun convertToRegex(pattern: String): Pattern {
            var regex = pattern
                .replace(".", "\\.")
                .replace("*", ".*")
                .replace("?", ".")
                .replace("[", "\\[")
                .replace("]", "\\]")
            
            // 处理 ** 通配符
            regex = regex.replace("\\.\\*\\.\\*", ".*")
            
            // 如果不以 / 开头，则匹配任何位置
            if (!regex.startsWith("/")) {
                regex = ".*$regex"
            } else {
                regex = regex.substring(1) // 移除开头的 /
            }
            
            // 添加结尾匹配
            regex = "^$regex$"
            
            return Pattern.compile(regex)
        }
    }
    
    fun matches(file: VirtualFile, relativePath: String): Boolean {
        // 如果规则指定了目录，但文件不是目录，则不匹配
        if (isDirectory && !file.isDirectory) {
            return false
        }
        
        return regex.matcher(relativePath).matches()
    }
}
