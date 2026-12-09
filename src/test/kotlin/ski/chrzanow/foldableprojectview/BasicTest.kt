package ski.chrzanow.foldableprojectview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.vcs.git.GitIgnoreRule
import ski.chrzanow.foldableprojectview.vcs.hg.MercurialIgnoreRule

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
    fun testGlobCharacterClassMatching() {
        assertTrue("[Tt]est should match Test", PathUtils.matchesGlobPattern("[Tt]est", "Test"))
        assertTrue("[Tt]est should match test", PathUtils.matchesGlobPattern("[Tt]est", "test"))
        assertFalse("[Tt]est should not match best", PathUtils.matchesGlobPattern("[Tt]est", "best"))
        assertTrue("*.[oa] should match lib.a", PathUtils.matchesGlobPattern("*.[oa]", "lib.a"))
        assertFalse("*.[oa] should not match lib.c", PathUtils.matchesGlobPattern("*.[oa]", "lib.c"))
        assertTrue("Range should match", PathUtils.matchesGlobPattern("v[0-9].txt", "v7.txt"))
        assertFalse("Range should not match letters", PathUtils.matchesGlobPattern("v[0-9].txt", "vx.txt"))
    }

    @Test
    fun testGlobNegatedCharacterClassMatching() {
        assertTrue("[!abc] should match d", PathUtils.matchesGlobPattern("[!abc].md", "d.md"))
        assertFalse("[!abc] should not match a", PathUtils.matchesGlobPattern("[!abc].md", "a.md"))
        assertTrue("[^abc] is accepted as negation", PathUtils.matchesGlobPattern("[^abc].md", "d.md"))
        assertFalse("Negated class should not match path separator", PathUtils.matchesGlobPattern("a[!x]b", "a/b"))
    }

    @Test
    fun testGlobCharacterClassEdgeCases() {
        assertTrue("Leading ] is literal inside class", PathUtils.matchesGlobPattern("[]a]", "]"))
        assertTrue("Unclosed [ is literal", PathUtils.matchesGlobPattern("file[1", "file[1"))
        assertFalse("Unclosed [ should not act as class", PathUtils.matchesGlobPattern("file[1", "file1"))
        assertTrue("Nested [ is literal inside class", PathUtils.matchesGlobPattern("x[[a]", "x["))
        assertFalse("&& must not become regex intersection", PathUtils.matchesGlobPattern("[a&&b]", "c"))
        assertTrue("& is literal inside class", PathUtils.matchesGlobPattern("[a&&b]", "&"))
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

    @Test
    fun testGitignoreRuleWithMiddleSlashIsAnchored() {
        val rule = GitIgnoreRule.parse("src/generated")
        assertNotNull("Rule should parse", rule)
        assertTrue("Middle-slash rule should match from gitignore root", rule!!.matches("src/generated"))
        assertFalse("Middle-slash rule should not match at deeper levels", rule.matches("lib/src/generated"))
        assertTrue(
            "Middle-slash rule should be relative to the gitignore directory",
            rule.matches("module/src/generated", "module"),
        )
    }

    @Test
    fun testGitignoreRuleWithLeadingDoubleStarMatchesAnyLevel() {
        val rule = GitIgnoreRule.parse("**/generated/out")
        assertNotNull("Rule should parse", rule)
        assertTrue("Leading ** should match at root", rule!!.matches("generated/out"))
        assertTrue("Leading ** should match at deeper levels", rule.matches("a/b/generated/out"))
    }

    @Test
    fun testMercurialGlobWithSlashMatchesAnyLevel() {
        val rule = MercurialIgnoreRule.parse("build/*.o", MercurialIgnoreRule.Syntax.GLOB)
        assertTrue("hg glob should match at root", rule.matches("build/a.o"))
        assertTrue("hg glob is not rooted and should match at deeper levels", rule.matches("lib/build/a.o"))
        assertFalse("hg glob should not match partial segment", rule.matches("mybuild/a.o"))
    }
}
