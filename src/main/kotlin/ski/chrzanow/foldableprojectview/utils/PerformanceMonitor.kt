package ski.chrzanow.foldableprojectview.utils

import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 性能监控工具类
 * 用于监控和记录关键操作的执行时间
 */
object PerformanceMonitor {
    private val LOG = Logger.getInstance(PerformanceMonitor::class.java)

    // 性能阈值（毫秒）
    private const val SLOW_OPERATION_THRESHOLD = 100L
    private const val VERY_SLOW_OPERATION_THRESHOLD = 500L

    /**
     * 测量操作执行时间
     */
    inline fun <T> measureTime(
        operation: String,
        block: () -> T,
    ): T {
        val start = System.currentTimeMillis()
        return try {
            block()
        } finally {
            val duration = System.currentTimeMillis() - start
            logPerformance(operation, duration)
        }
    }

    /**
     * 测量操作执行时间（带参数）
     */
    inline fun <T> measureTime(
        operation: String,
        params: String,
        block: () -> T,
    ): T {
        val start = System.currentTimeMillis()
        return try {
            block()
        } finally {
            val duration = System.currentTimeMillis() - start
            logPerformance("$operation($params)", duration)
        }
    }

    /**
     * 记录性能日志
     */
    @PublishedApi
    internal fun logPerformance(
        operation: String,
        duration: Long,
    ) {
        when {
            duration >= VERY_SLOW_OPERATION_THRESHOLD -> {
                LOG.warn("VERY SLOW: $operation took ${duration}ms")
            }
            duration >= SLOW_OPERATION_THRESHOLD -> {
                LOG.info("SLOW: $operation took ${duration}ms")
            }
            // 只在调试模式下记录快速操作
            LOG.isDebugEnabled -> {
                LOG.debug("$operation took ${duration}ms")
            }
        }
    }

    /**
     * 线程安全的计数器，用于统计操作频率
     * 使用ConcurrentHashMap和AtomicLong提升并发性能
     */
    private val operationCounters = ConcurrentHashMap<String, AtomicLong>()

    /**
     * 增加操作计数
     */
    fun incrementCounter(operation: String) {
        operationCounters.computeIfAbsent(operation) { AtomicLong(0) }.incrementAndGet()
    }

    /**
     * 重置所有计数器
     */
    fun resetCounters() {
        operationCounters.clear()
    }

    /**
     * 打印性能统计信息
     */
    fun printStats() {
        if (operationCounters.isNotEmpty()) {
            LOG.info("Performance Statistics:")
            operationCounters.forEach { (operation, counter) ->
                LOG.info("  $operation: ${counter.get()} times")
            }
        }
    }
}
