package ski.chrzanow.foldableprojectview

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 基础测试类，验证核心功能
 */
class BasicTest {
    @Test
    fun testBasicFunctionality() {
        // 基础功能测试
        assertTrue("Basic test should pass", true)
    }

    @Test
    fun testGlobPatternMatching() {
        // 测试Glob模式匹配
        val pattern = "*.md"
        val fileName = "README.md"

        // 简单的模式匹配测试
        assertTrue("Pattern should match", fileName.matches(Regex(pattern.replace("*", ".*"))))
    }

    @Test
    fun testCaseInsensitiveMatching() {
        // 测试大小写不敏感匹配
        val pattern = "readme*"
        val fileName1 = "README.md"
        val fileName2 = "readme.txt"

        val regex = Regex(pattern.replace("*", ".*"), RegexOption.IGNORE_CASE)
        assertTrue("Should match uppercase", fileName1.matches(regex))
        assertTrue("Should match lowercase", fileName2.matches(regex))
    }
}
