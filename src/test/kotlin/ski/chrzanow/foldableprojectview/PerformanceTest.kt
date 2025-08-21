package ski.chrzanow.foldableprojectview

import org.junit.Test
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.PerformanceMonitor
import kotlin.system.measureTimeMillis

/**
 * 性能测试类，验证优化效果
 */
class PerformanceTest {
    @Test
    fun testLRUCachePerformance() {
        val cache = LRUCache<String, String>(1000)
        val iterations = 10000

        // 测试写入性能
        val writeTime =
            measureTimeMillis {
                repeat(iterations) { i ->
                    cache.put("key$i", "value$i")
                }
            }

        // 测试读取性能
        val readTime =
            measureTimeMillis {
                repeat(iterations) { i ->
                    cache.get("key$i")
                }
            }

        println("LRUCache Performance:")
        println("  Write $iterations items: ${writeTime}ms")
        println("  Read $iterations items: ${readTime}ms")

        // 基本断言 - 操作应该在合理时间内完成
        assert(writeTime < 1000) { "Write performance too slow: ${writeTime}ms" }
        assert(readTime < 500) { "Read performance too slow: ${readTime}ms" }
    }

    @Test
    fun testGlobPatternCachePerformance() {
        val patterns = listOf("*.md", "*.txt", "*.java", "*.kt", "*.xml", "test*", "*config*")
        val testNames = (1..1000).map { "testfile$it.kt" }
        val iterations = 5

        // 第一次运行 - 缓存预热
        measureTimeMillis {
            repeat(iterations) {
                testNames.forEach { name ->
                    patterns.forEach { pattern ->
                        PathUtils.matchesGlobPattern(pattern, name)
                    }
                }
            }
        }

        // 第二次运行 - 测试缓存效果
        val cachedTime =
            measureTimeMillis {
                repeat(iterations) {
                    testNames.forEach { name ->
                        patterns.forEach { pattern ->
                            PathUtils.matchesGlobPattern(pattern, name)
                        }
                    }
                }
            }

        println("Glob Pattern Cache Performance:")
        println("  ${patterns.size} patterns × ${testNames.size} names × $iterations iterations: ${cachedTime}ms")

        // 缓存后的性能应该很好
        assert(cachedTime < 100) { "Cached pattern matching too slow: ${cachedTime}ms" }
    }

    @Test
    fun testPerformanceMonitorBasicFunctionality() {
        // 简单测试性能监控功能是否正常工作
        var executed = false

        PerformanceMonitor.measureTime("test_operation") {
            executed = true
            Thread.sleep(1) // 确保有一些执行时间
        }

        assert(executed) { "Performance monitor should execute the block" }

        // 测试计数器功能
        PerformanceMonitor.incrementCounter("test_counter")
        PerformanceMonitor.incrementCounter("test_counter")

        // 基本功能验证完成
        PerformanceMonitor.resetCounters()
    }

    @Test
    fun testConcurrentCounterPerformance() {
        val threads = 4
        val iterationsPerThread = 2500
        val totalIterations = threads * iterationsPerThread

        val time =
            measureTimeMillis {
                val threadList =
                    (1..threads).map { threadId ->
                        Thread {
                            repeat(iterationsPerThread) { i ->
                                PerformanceMonitor.incrementCounter("test_counter_$threadId")
                                PerformanceMonitor.incrementCounter("shared_counter")
                            }
                        }
                    }

                threadList.forEach { it.start() }
                threadList.forEach { it.join() }
            }

        println("Concurrent Counter Performance:")
        println("  $threads threads × $iterationsPerThread increments = $totalIterations total: ${time}ms")

        // 并发计数器性能应该合理
        assert(time < 1000) { "Concurrent counter performance too slow: ${time}ms" }

        // 清理计数器
        PerformanceMonitor.resetCounters()
    }
}
