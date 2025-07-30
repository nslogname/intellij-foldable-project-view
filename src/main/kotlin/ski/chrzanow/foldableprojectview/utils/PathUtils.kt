package ski.chrzanow.foldableprojectview.utils

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/**
 * 统一的路径处理工具类
 * 避免在多个类中重复实现相同的路径处理逻辑
 */
object PathUtils {
    
    /**
     * 获取文件相对于项目根目录的路径
     * 
     * @param file 要处理的虚拟文件
     * @param project 项目实例
     * @return 相对路径，如果文件不在项目内则返回 null
     */
    fun getRelativePath(file: VirtualFile, project: Project): String? {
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
    
    /**
     * 检查路径是否为项目根目录
     */
    fun isProjectRoot(file: VirtualFile, project: Project): Boolean {
        val projectBasePath = project.basePath ?: return false
        return file.path == projectBasePath
    }
    
    /**
     * 规范化路径分隔符
     */
    fun normalizePath(path: String): String {
        return path.replace('\\', '/')
    }
    
    /**
     * 检查路径是否匹配 glob 模式
     */
    fun matchesGlobPattern(pattern: String, name: String): Boolean {
        if (pattern.isEmpty()) return false

        // Convert glob pattern to regex
        val regexPattern = pattern
            .replace(".", "\\.")
            .replace("*", ".*")
            .replace("?", ".")

        return try {
            Regex(regexPattern).matches(name)
        } catch (e: Exception) {
            false
        }
    }
}
