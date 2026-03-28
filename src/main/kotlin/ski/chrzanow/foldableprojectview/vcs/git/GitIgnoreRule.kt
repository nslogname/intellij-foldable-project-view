package ski.chrzanow.foldableprojectview.vcs.git

import com.intellij.openapi.vfs.VirtualFile
import java.util.regex.Pattern

data class GitIgnoreRule(
    val isNegation: Boolean,
    val isDirectory: Boolean,
    private val regex: Pattern,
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

            val regex = convertToRegex(pattern)

            return GitIgnoreRule(isNegation, isDirectory, regex)
        }

        private fun convertToRegex(pattern: String): Pattern {
            var regex = pattern

            regex =
                regex
                    .replace("\\", "\\\\")
                    .replace(".", "\\.")
                    .replace("+", "\\+")
                    .replace("^", "\\^")
                    .replace("$", "\\$")
                    .replace("(", "\\(")
                    .replace(")", "\\)")
                    .replace("{", "\\{")
                    .replace("}", "\\}")
                    .replace("[", "\\[")
                    .replace("]", "\\]")
                    .replace("|", "\\|")

            regex = regex.replace("**/", "(?:.*/)?")
            regex = regex.replace("/**", "(?:/.*)?")
            regex = regex.replace("*", "[^/]*")
            regex = regex.replace("?", "[^/]")

            regex =
                if (regex.startsWith("/")) {
                    "^${regex.substring(1)}$"
                } else {
                    "(?:^|.*/)" + regex + "$"
                }

            return Pattern.compile(regex)
        }
    }

    fun matches(
        file: VirtualFile,
        relativePath: String,
        gitignorePath: String = "",
    ): Boolean {
        if (isDirectory && !file.isDirectory) {
            return false
        }

        val pathToMatch =
            if (gitignorePath.isEmpty()) {
                relativePath
            } else {
                if (relativePath.startsWith("$gitignorePath/")) {
                    relativePath.substring(gitignorePath.length + 1)
                } else {
                    relativePath
                }
            }

        return regex.matcher(pathToMatch).matches()
    }
}
