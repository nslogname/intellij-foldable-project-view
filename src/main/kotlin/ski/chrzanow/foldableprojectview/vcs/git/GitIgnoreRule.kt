package ski.chrzanow.foldableprojectview.vcs.git

import java.util.regex.Pattern

data class GitIgnoreRule(
    val isNegation: Boolean,
    val isDirectory: Boolean,
    private val regex: Pattern,
    private val descendantRegex: Pattern?,
) {
    companion object {
        fun parse(line: String): GitIgnoreRule? {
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

            val regex = convertToRegex(pattern, false)
            val descendantRegex =
                if (isDirectory) {
                    convertToRegex(pattern, true)
                } else {
                    null
                }

            return GitIgnoreRule(isNegation, isDirectory, regex, descendantRegex)
        }

        private fun convertToRegex(
            pattern: String,
            matchDescendant: Boolean,
        ): Pattern {
            // git 规范：模式开头或中间出现 '/'（结尾 '/' 已在 parse 中剥离）即相对 .gitignore 所在目录锚定
            val anchored = pattern.contains('/')
            val sb = StringBuilder()
            var i = 0
            val len = pattern.length

            while (i < len) {
                when {
                    // Backslash escape: treat next char as literal
                    pattern[i] == '\\' && i + 1 < len -> {
                        val next = pattern[i + 1]
                        if (next in ".*+?^\${}()|[]\\") {
                            sb.append('\\').append(next)
                        } else {
                            sb.append(next)
                        }
                        i += 2
                    }
                    // Character class [...] — pass through verbatim, normalise [!→[^
                    pattern[i] == '[' -> {
                        val closeIdx = findCharClassEnd(pattern, i + 1)
                        if (closeIdx < 0) {
                            sb.append("\\[")
                            i++
                        } else {
                            sb.append('[')
                            i++
                            if (i < len && pattern[i] == '!') {
                                sb.append('^')
                                i++
                            }
                            while (i <= closeIdx) {
                                if (pattern[i] == '\\' && i + 1 <= closeIdx) {
                                    sb.append('\\').append(pattern[i + 1])
                                    i += 2
                                } else {
                                    sb.append(pattern[i])
                                    i++
                                }
                            }
                        }
                    }
                    // /** at end: match all files inside directory (includes the slash)
                    pattern[i] == '/' && i + 1 < len && pattern[i + 1] == '*' &&
                        i + 2 < len && pattern[i + 2] == '*' && i + 3 == len -> {
                        sb.append("(?:/.*)?")
                        i += 3
                    }
                    // **/ : match zero or more path components
                    pattern[i] == '*' && i + 1 < len && pattern[i + 1] == '*' &&
                        i + 2 < len && pattern[i + 2] == '/' -> {
                        sb.append("(?:.*/)?")
                        i += 3
                    }
                    // ** generic: match anything including /
                    pattern[i] == '*' && i + 1 < len && pattern[i + 1] == '*' -> {
                        sb.append(".*")
                        i += 2
                    }
                    // Single *: match anything except /
                    pattern[i] == '*' -> {
                        sb.append("[^/]*")
                        i++
                    }
                    // ?: match any single char except /
                    pattern[i] == '?' -> {
                        sb.append("[^/]")
                        i++
                    }
                    // Regex special chars that need escaping ([ handled above)
                    pattern[i] in ".+^$|(){}]" -> {
                        sb.append('\\').append(pattern[i])
                        i++
                    }
                    else -> {
                        sb.append(pattern[i])
                        i++
                    }
                }
            }

            val built = sb.toString()
            val regexStr =
                if (anchored) {
                    val inner = if (built.startsWith("/")) built.substring(1) else built
                    "^$inner${if (matchDescendant) "/.*" else ""}$"
                } else {
                    "(?:^|.*/)" + built + if (matchDescendant) "/.*$" else "$"
                }

            return Pattern.compile(regexStr)
        }

        /**
         * 找到字符类 [...] 的闭合 ] 的索引（start 为 [ 之后的第一个字符位置）。
         * 遵循 POSIX fnmatch：[! 或 [ 后紧跟的第一个 ] 视为字面量，不关闭类。
         * 返回 -1 表示未找到闭合括号。
         */
        private fun findCharClassEnd(
            pattern: String,
            start: Int,
        ): Int {
            var i = start
            if (i < pattern.length && pattern[i] == '!') i++
            if (i < pattern.length && pattern[i] == ']') i++
            while (i < pattern.length) {
                when (pattern[i]) {
                    ']' -> return i
                    '\\' -> i += 2
                    else -> i++
                }
            }
            return -1
        }
    }

    fun matches(
        relativePath: String,
        gitignorePath: String = "",
        targetIsDirectory: Boolean = false,
    ): Boolean {
        val pathToMatch =
            if (gitignorePath.isEmpty()) {
                relativePath
            } else {
                if (relativePath.startsWith("$gitignorePath/")) {
                    relativePath.substring(gitignorePath.length + 1)
                } else {
                    return false
                }
            }

        if (!isDirectory) {
            return regex.matcher(pathToMatch).matches()
        }
        return descendantRegex?.matcher(pathToMatch)?.matches() == true ||
            targetIsDirectory && regex.matcher(pathToMatch).matches()
    }
}
