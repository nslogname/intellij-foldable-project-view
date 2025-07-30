package ski.chrzanow.foldableprojectview.indexing

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ContentEntry
import com.intellij.openapi.roots.ModifiableRootModel
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.FileBasedIndex
import ski.chrzanow.foldableprojectview.gitignore.GitIgnoreIndexManager
import java.util.concurrent.ConcurrentHashMap

/**
 * 项目索引排除管理器
 * 负责管理项目索引中文件的包含/排除状态
 */
@Service(Service.Level.PROJECT)
class ProjectIndexExclusionManager(private val project: Project) {
    
    companion object {
        private val LOG = Logger.getInstance(ProjectIndexExclusionManager::class.java)
        
        fun getInstance(project: Project): ProjectIndexExclusionManager {
            return project.getService(ProjectIndexExclusionManager::class.java)
        }
    }
    
    // 当前被排除的文件/目录
    private val excludedPaths = ConcurrentHashMap<String, VirtualFile>()
    
    // GitIgnore 管理器
    private val gitIgnoreManager: GitIgnoreIndexManager by lazy {
        GitIgnoreIndexManager.getInstance(project)
    }
    
    init {
        // 监听 GitIgnore 变化
        gitIgnoreManager.addChangeCallback {
            updateProjectExclusions()
        }
        
        // 初始化时更新排除列表
        ApplicationManager.getApplication().invokeLater {
            updateProjectExclusions()
        }
    }
    
    /**
     * 更新项目排除列表
     */
    fun updateProjectExclusions() {
        ApplicationManager.getApplication().runWriteAction {
            try {
                val ignoredFiles = gitIgnoreManager.getAllIgnoredFiles()
                val newExclusions = mutableSetOf<VirtualFile>()
                val removedExclusions = mutableSetOf<VirtualFile>()
                
                // 找出新增的排除项
                ignoredFiles.forEach { file ->
                    val relativePath = getRelativePath(file)
                    if (relativePath != null && !excludedPaths.containsKey(relativePath)) {
                        newExclusions.add(file)
                    }
                }
                
                // 找出需要移除的排除项
                excludedPaths.values.forEach { file ->
                    if (!ignoredFiles.contains(file)) {
                        removedExclusions.add(file)
                    }
                }
                
                // 应用变更
                if (newExclusions.isNotEmpty() || removedExclusions.isNotEmpty()) {
                    updateModuleExclusions(newExclusions, removedExclusions)
                    updateExcludedPathsCache(ignoredFiles)
                    
                    LOG.info("Updated project exclusions: +${newExclusions.size}, -${removedExclusions.size}")
                }
                
            } catch (e: Exception) {
                LOG.error("Failed to update project exclusions", e)
            }
        }
    }
    
    /**
     * 手动排除文件/目录
     */
    fun excludeFile(file: VirtualFile) {
        ApplicationManager.getApplication().runWriteAction {
            try {
                addExclusionToModule(file)
                val relativePath = getRelativePath(file)
                if (relativePath != null) {
                    excludedPaths[relativePath] = file
                }
                
                // 重新索引
                FileBasedIndex.getInstance().requestReindex(file)
                
                LOG.info("Manually excluded file: ${file.path}")
            } catch (e: Exception) {
                LOG.error("Failed to exclude file: ${file.path}", e)
            }
        }
    }
    
    /**
     * 手动包含文件/目录
     */
    fun includeFile(file: VirtualFile) {
        ApplicationManager.getApplication().runWriteAction {
            try {
                removeExclusionFromModule(file)
                val relativePath = getRelativePath(file)
                if (relativePath != null) {
                    excludedPaths.remove(relativePath)
                }
                
                // 重新索引
                FileBasedIndex.getInstance().requestReindex(file)
                
                LOG.info("Manually included file: ${file.path}")
            } catch (e: Exception) {
                LOG.error("Failed to include file: ${file.path}", e)
            }
        }
    }
    
    /**
     * 检查文件是否被排除
     */
    fun isExcluded(file: VirtualFile): Boolean {
        val relativePath = getRelativePath(file) ?: return false
        return excludedPaths.containsKey(relativePath)
    }
    
    /**
     * 获取所有被排除的文件
     */
    fun getExcludedFiles(): Collection<VirtualFile> {
        return excludedPaths.values
    }
    
    /**
     * 强制刷新所有排除项
     */
    fun refreshExclusions() {
        ApplicationManager.getApplication().invokeLater {
            updateProjectExclusions()
        }
    }
    
    private fun updateModuleExclusions(
        newExclusions: Set<VirtualFile>,
        removedExclusions: Set<VirtualFile>
    ) {
        val moduleManager = com.intellij.openapi.module.ModuleManager.getInstance(project)
        val modules = moduleManager.modules

        modules.forEach { module ->
            val rootManager = ModuleRootManager.getInstance(module)
            val modifiableModel = rootManager.modifiableModel

            try {
                var modified = false

                // 添加新的排除项
                newExclusions.forEach { file ->
                    if (addExclusionToModel(modifiableModel, file)) {
                        modified = true
                    }
                }

                // 移除排除项
                removedExclusions.forEach { file ->
                    if (removeExclusionFromModel(modifiableModel, file)) {
                        modified = true
                    }
                }

                if (modified) {
                    modifiableModel.commit()
                } else {
                    modifiableModel.dispose()
                }

            } catch (e: Exception) {
                modifiableModel.dispose()
                throw e
            }
        }
    }
    
    private fun addExclusionToModule(file: VirtualFile) {
        val moduleManager = com.intellij.openapi.module.ModuleManager.getInstance(project)
        val modules = moduleManager.modules

        modules.forEach { module ->
            val rootManager = ModuleRootManager.getInstance(module)
            val modifiableModel = rootManager.modifiableModel

            try {
                if (addExclusionToModel(modifiableModel, file)) {
                    modifiableModel.commit()
                } else {
                    modifiableModel.dispose()
                }
            } catch (e: Exception) {
                modifiableModel.dispose()
                throw e
            }
        }
    }
    
    private fun removeExclusionFromModule(file: VirtualFile) {
        val moduleManager = com.intellij.openapi.module.ModuleManager.getInstance(project)
        val modules = moduleManager.modules

        modules.forEach { module ->
            val rootManager = ModuleRootManager.getInstance(module)
            val modifiableModel = rootManager.modifiableModel

            try {
                if (removeExclusionFromModel(modifiableModel, file)) {
                    modifiableModel.commit()
                } else {
                    modifiableModel.dispose()
                }
            } catch (e: Exception) {
                modifiableModel.dispose()
                throw e
            }
        }
    }
    
    private fun addExclusionToModel(model: ModifiableRootModel, file: VirtualFile): Boolean {
        val contentEntries = model.contentEntries
        
        contentEntries.forEach { contentEntry ->
            if (isUnderContentRoot(file, contentEntry)) {
                // 检查是否已经被排除
                val existingExclusions = contentEntry.excludeFolders
                val alreadyExcluded = existingExclusions.any { it.file == file }
                
                if (!alreadyExcluded) {
                    contentEntry.addExcludeFolder(file)
                    return true
                }
            }
        }
        
        return false
    }
    
    private fun removeExclusionFromModel(model: ModifiableRootModel, file: VirtualFile): Boolean {
        val contentEntries = model.contentEntries
        var removed = false
        
        contentEntries.forEach { contentEntry ->
            val excludeFolders = contentEntry.excludeFolders.toList()
            excludeFolders.forEach { excludeFolder ->
                if (excludeFolder.file == file) {
                    contentEntry.removeExcludeFolder(excludeFolder)
                    removed = true
                }
            }
        }
        
        return removed
    }
    
    private fun isUnderContentRoot(file: VirtualFile, contentEntry: ContentEntry): Boolean {
        val contentRoot = contentEntry.file ?: return false
        return file.path.startsWith(contentRoot.path)
    }
    
    private fun updateExcludedPathsCache(ignoredFiles: Set<VirtualFile>) {
        excludedPaths.clear()
        ignoredFiles.forEach { file ->
            val relativePath = getRelativePath(file)
            if (relativePath != null) {
                excludedPaths[relativePath] = file
            }
        }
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
}
