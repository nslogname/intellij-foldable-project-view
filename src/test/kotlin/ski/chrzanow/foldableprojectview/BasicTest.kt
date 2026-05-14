package ski.chrzanow.foldableprojectview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.vcs.git.GitIgnoreRule

/**
 * 基础测试类，验证核心功能
 */
class BasicTest {
    @Test
    fun testGlobPatternMatching() {
        assertTrue("Pattern should match markdown file", PathUtils.matchesGlobPattern("*.md", "README.md"))
        assertFalse("Pattern should not match text file", PathUtils.matchesGlobPattern("*.md", "README.txt"))
    }

    @Test
    fun testRecursiveGlobPatternMatching() {
        assertTrue(
            "Recursive pattern should match nested markdown file",
            PathUtils.matchesGlobPattern("docs/**/*.md", "docs/api/index.md"),
        )
        assertFalse(
            "Single-level pattern should not match nested markdown file",
            PathUtils.matchesGlobPattern("docs/*.md", "docs/api/index.md"),
        )
    }

    @Test
    fun testEmptyGlobPatternDoesNotMatch() {
        assertFalse("Empty pattern should not match", PathUtils.matchesGlobPattern("", "README.md"))
    }

    @Test
    fun testDirectoryGitignoreRuleMatchesDescendantFiles() {
        val rule = GitIgnoreRule.parse("build/")
        assertNotNull("Directory rule should parse", rule)
        assertTrue(
            "Directory rule should match direct descendants",
            rule!!.matches("build/a.log"),
        )
        assertTrue(
            "Directory rule should match nested directory descendants",
            rule.matches("module/build/a.log"),
        )
        assertFalse(
            "Directory rule should not match sibling names",
            rule.matches("builder/a.log"),
        )
        assertFalse(
            "Directory rule should not match same-named files",
            rule.matches("build"),
        )
        assertTrue(
            "Directory rule should match the directory itself",
            rule.matches("build", targetIsDirectory = true),
        )
    }

    @Test
    fun testGitignoreRuleScopeUsesGitignoreDirectory() {
        val rule = GitIgnoreRule.parse("*.log")
        assertNotNull("Rule should parse", rule)
        assertTrue(
            "Rule should match files below the gitignore directory",
            rule!!.matches("src/app.log", "src"),
        )
        assertFalse(
            "Rule should not match files outside the gitignore directory",
            rule.matches("docs/app.log", "src"),
        )
    }

    @Test
    fun testAnchoredDirectoryRuleIsRelativeToGitignoreDirectory() {
        val rule = GitIgnoreRule.parse("/build/")
        assertNotNull("Anchored directory rule should parse", rule)
        assertTrue(
            "Anchored directory rule should match below the gitignore directory",
            rule!!.matches("module/build/a.log", "module"),
        )
        assertFalse(
            "Anchored directory rule should not match deeper sibling paths",
            rule.matches("module/src/build/a.log", "module"),
        )
    }
}
