package ski.chrzanow.foldableprojectview.utils

import com.github.benmanes.caffeine.cache.Caffeine
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * 统一的路径处理工具类
 * 避免在多个类中重复实现相同的路径处理逻辑
 */
object PathUtils {
    // 使用 Caffeine 缓存 glob 模式编译结果
    private val patternCache =
        Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterAccess(30, TimeUnit.MINUTES)
            .build<String, Pattern>()

    // 无效模式标记
    private val INVALID_PATTERN: Pattern = Pattern.compile("(?!.*)")

    /**
     * 获取文件相对于项目根目录的路径
     */
    fun getRelativePath(
        file: VirtualFile,
        project: Project,
    ): String? {
        val projectBasePath = project.basePath ?: return null
        val filePath = file.path

        return if (filePath.startsWith(projectBasePath)) {
            if (filePath.length == projectBasePath.length) {
                ""
            } else if (filePath.length > projectBasePath.length && filePath[projectBasePath.length] == '/') {
                filePath.substring(projectBasePath.length + 1)
            } else {
                null
            }
        } else {
            null
        }
    }

    /**
     * 检查路径是否匹配 glob 模式
     * 支持: * (任意字符), ? (单个字符), ** (递归目录)
     */
    fun matchesGlobPattern(
        pattern: String,
        name: String,
    ): Boolean {
        if (pattern.isEmpty()) return false

        val regex = patternCache.get(pattern) { convertGlobToRegex(it) }
        return regex != INVALID_PATTERN && regex.matcher(name).matches()
    }

    /**
     * 将 glob 模式转换为正则表达式
     * 支持更完整的 glob 语法
     */
    private fun convertGlobToRegex(pattern: String): Pattern {
        return try {
            val regex = StringBuilder()
            var i = 0
            while (i < pattern.length) {
                when (val c = pattern[i]) {
                    '*' -> {
                        if (i + 1 < pattern.length && pattern[i + 1] == '*') {
                            // ** 匹配任意路径（包括 /）
                            regex.append(".*")
                            i++
                        } else {
                            // * 匹配除 / 外的任意字符
                            regex.append("[^/]*")
                        }
                    }
                    '?' -> regex.append("[^/]")
                    '.' -> regex.append("\\.")
                    '\\' -> regex.append("\\\\")
                    '+', '^', '$', '|', '(', ')', '{', '}', '[', ']' -> {
                        regex.append("\\").append(c)
                    }
                    else -> regex.append(c)
                }
                i++
            }
            Pattern.compile(regex.toString())
        } catch (_: Exception) {
            INVALID_PATTERN
        }
    }
}
