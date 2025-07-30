package ski.chrzanow.foldableprojectview.gitignore

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.ProjectScope
import com.intellij.util.indexing.FileBasedIndex
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * GitIgnore 索引管理器
 * 负责解析 .gitignore 文件并管理项目索引的包含/排除状态
 */
@Service(Service.Level.PROJECT)
class GitIgnoreIndexManager(private val project: Project) {
    
    companion object {
        private val LOG = Logger.getInstance(GitIgnoreIndexManager::class.java)
        
        fun getInstance(project: Project): GitIgnoreIndexManager {
            return project.getService(GitIgnoreIndexManager::class.java)
        }
    }
    
    // 缓存已解析的 .gitignore 规则
    private val gitignoreRules = ConcurrentHashMap<VirtualFile, List<GitIgnoreRule>>()
    
    // 缓存被忽略的文件路径
    private val ignoredPaths = ConcurrentHashMap<String, Boolean>()
    
    // 项目文件索引
    private val projectFileIndex: ProjectFileIndex by lazy {
        ProjectFileIndex.getInstance(project)
    }
    
    // 回调函数列表
    private val changeCallbacks = mutableListOf<() -> Unit>()
    
    init {
        setupFileListener()
        loadAllGitignoreFiles()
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
        val relativePath = getRelativePath(file) ?: return false
        
        // 检查缓存
        ignoredPaths[relativePath]?.let { return it }
        
        // 检查所有适用的 .gitignore 规则
        val ignored = checkIgnoreRules(file, relativePath)
        
        // 缓存结果
        ignoredPaths[relativePath] = ignored
        
        return ignored
    }
    
    /**
     * 检查文件是否被 .gitignore 忽略（通过路径）
     */
    fun isIgnored(relativePath: String): Boolean {
        // 检查缓存
        ignoredPaths[relativePath]?.let { return it }
        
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
                val relativePath = getRelativePath(file)
                if (relativePath != null) {
                    ignoredPaths.remove(relativePath)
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
                    val relativePath = getRelativePath(file)
                    if (relativePath != null) {
                        ignoredPaths.remove(relativePath)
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
        ignoredPaths.clear()
        gitignoreRules.clear()
        loadAllGitignoreFiles()
        notifyCallbacks()
    }
    
    private fun setupFileListener() {
        val connection = project.messageBus.connect(project)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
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
            } else if (child.isDirectory && !isIgnored(child)) {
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
        gitignoreRules.values.forEach { rules ->
            rules.forEach { rule ->
                if (rule.matches(file, relativePath)) {
                    return !rule.isNegation // 如果是否定规则，则不忽略
                }
            }
        }
        return false
    }
    
    private fun getRelativePath(file: VirtualFile): String? {
        val projectBasePath = project.basePath ?: return null
        val filePath = file.path

        return if (filePath.startsWith(projectBasePath)) {
            // 如果文件路径正好等于项目路径，返回空字符串（表示项目根目录）
            if (filePath.length == projectBasePath.length) {
                ""
            } else if (filePath.length > projectBasePath.length && filePath[projectBasePath.length] == '/') {
                // 确保路径分隔符存在，然后跳过它
                filePath.substring(projectBasePath.length + 1)
            } else {
                // 路径不是项目的子路径
                null
            }
        } else {
            null
        }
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
