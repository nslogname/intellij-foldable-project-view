package ski.chrzanow.foldableprojectview.utils

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * 统一的路径处理工具类
 * 避免在多个类中重复实现相同的路径处理逻辑
 */
object PathUtils {
    // Glob模式缓存，避免重复编译正则表达式
    // 使用特殊值表示无效模式，而不是null
    private val patternCache = ConcurrentHashMap<String, Regex>()
    private val INVALID_PATTERN = Regex("(?!.*)") // 永不匹配的模式

    // 缓存大小限制，避免内存泄漏
    private const val MAX_PATTERN_CACHE_SIZE = 1000

    /**
     * 获取文件相对于项目根目录的路径
     *
     * @param file 要处理的虚拟文件
     * @param project 项目实例
     * @return 相对路径，如果文件不在项目内则返回 null
     */
    fun getRelativePath(
        file: VirtualFile,
        project: Project,
    ): String? {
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
     * 检查路径是否匹配 glob 模式
     * 使用缓存避免重复编译正则表达式，提升性能
     */
    fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        if (pattern.isEmpty()) return false

        // 从缓存获取或创建正则表达式
        val regex = getOrCreateRegex(pattern)

        return regex != INVALID_PATTERN && regex.matches(name)
    }

    /**
     * 获取或创建缓存的正则表达式
     */
    private fun getOrCreateRegex(pattern: String): Regex {
        // 先检查缓存
        patternCache[pattern]?.let { return it }

        val regex =
            try {
                // 清理缓存以防止内存泄漏
                if (patternCache.size > MAX_PATTERN_CACHE_SIZE) {
                    clearOldPatterns()
                }

                // Convert glob pattern to regex
                val regexPattern =
                    pattern
                        .replace(".", "\\.")
                        .replace("*", ".*")
                        .replace("?", ".")

                Regex(regexPattern)
            } catch (_: Exception) {
                // 无效模式返回特殊标记
                INVALID_PATTERN
            }

        patternCache[pattern] = regex
        return regex
    }

    /**
     * 清理旧的模式缓存
     */
    private fun clearOldPatterns() {
        if (patternCache.size > MAX_PATTERN_CACHE_SIZE * 0.8) {
            // 清理一半的缓存
            val toRemove = patternCache.keys.take(patternCache.size / 2)
            toRemove.forEach { patternCache.remove(it) }
        }
    }
}
