package ski.chrzanow.foldableprojectview.vcs.hg

import java.util.regex.Pattern

/**
 * Mercurial .hgignore 单条规则。
 *
 * `.hgignore` 支持两种语法，可在文件中通过 `syntax: glob` / `syntax: regexp` 指令切换：
 * - GLOB：与 fnmatch / Unix shell 类似（含 `/` 锚定到 repo root，否则匹配任意路径段）
 * - REGEXP：Python 正则（hg 默认语法，与 Java 正则大致兼容；用 re.search 语义）
 */
sealed class MercurialIgnoreRule {
    abstract fun matches(relativePath: String): Boolean

    enum class Syntax { GLOB, REGEXP }

    private class Glob(private val regex: Pattern) : MercurialIgnoreRule() {
        // glob 编译后已含完整锚定，使用 matches() 要求整串匹配
        override fun matches(relativePath: String): Boolean = regex.matcher(relativePath).matches()
    }

    private class Regexp(private val regex: Pattern) : MercurialIgnoreRule() {
        // hg regexp 走 Python re.search 语义：可在路径任意位置出现
        override fun matches(relativePath: String): Boolean = regex.matcher(relativePath).find()
    }

    companion object {
        /**
         * 解析失败（pattern 编译异常）会抛出原始 [java.util.regex.PatternSyntaxException] 等异常，
         * 由调用方决定如何处理（通常是打日志后跳过该行）。
         * 这种"快速失败"模式让无效规则在日志中可见，避免被静默丢弃后用户无从诊断。
         */
        fun parse(
            line: String,
            syntax: Syntax,
        ): MercurialIgnoreRule =
            when (syntax) {
                Syntax.GLOB -> Glob(Pattern.compile(globToRegex(line)))
                Syntax.REGEXP -> Regexp(Pattern.compile(pythonRegexToJavaRegex(line)))
            }

        /**
         * hg glob → Java regex。
         * - 含 `/`：锚定到路径起始（相对 hg root）
         * - 不含 `/`：可匹配任意路径段（basename 模式）
         * - 同时允许"目录命中"：pattern 之后可附 `/...`
         */
        private fun globToRegex(glob: String): String {
            val sb = StringBuilder()
            var i = 0
            val len = glob.length
            while (i < len) {
                val c = glob[i]
                when {
                    c == '\\' && i + 1 < len -> {
                        val next = glob[i + 1]
                        if (next in ".*+?^\${}()|[]\\") sb.append('\\').append(next) else sb.append(next)
                        i += 2
                    }
                    c == '[' -> {
                        val close = glob.indexOf(']', i + 1)
                        if (close < 0) {
                            sb.append("\\[")
                            i++
                        } else {
                            sb.append('[')
                            i++
                            // POSIX/fnmatch glob 用 [!...] 表示否定，转为 Java 正则的 [^...]
                            if (i <= close && glob[i] == '!') {
                                sb.append('^')
                                i++
                            }
                            while (i <= close) {
                                sb.append(glob[i])
                                i++
                            }
                        }
                    }
                    c == '*' && i + 1 < len && glob[i + 1] == '*' -> {
                        sb.append(".*")
                        i += 2
                    }
                    c == '*' -> {
                        sb.append("[^/]*")
                        i++
                    }
                    c == '?' -> {
                        sb.append("[^/]")
                        i++
                    }
                    c in ".+^\$|(){}" -> {
                        sb.append('\\').append(c)
                        i++
                    }
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            val body = sb.toString()
            return if (glob.contains('/')) {
                "^$body(?:/.*)?$"
            } else {
                "(?:^|.*/)$body(?:/.*)?$"
            }
        }

        /**
         * Python 正则 → Java 正则（仅处理常见差异）：
         * - `(?P<name>...)` → `(?<name>...)`
         * - `(?P=name)` → `\k<name>`
         * 大多数 .hgignore 规则是简单字符类与限定符，无需转换。
         */
        private fun pythonRegexToJavaRegex(regex: String): String =
            regex
                .replace(Regex("\\(\\?P<"), "(?<")
                .replace(Regex("\\(\\?P=(\\w+)\\)"), "\\\\k<$1>")
    }
}
