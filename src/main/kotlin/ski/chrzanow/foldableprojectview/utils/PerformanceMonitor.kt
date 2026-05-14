package ski.chrzanow.foldableprojectview.utils

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 性能监控工具类
 * 用于监控和记录关键操作的执行时间
 */
object PerformanceMonitor {
    @PublishedApi
    internal val LOG = TaggedLogger.of(PerformanceMonitor::class.java, "perf")

    // 性能阈值（毫秒）
    @PublishedApi
    internal const val SLOW_OPERATION_THRESHOLD = 100L

    @PublishedApi
    internal const val VERY_SLOW_OPERATION_THRESHOLD = 500L

    /**
     * 测量操作执行时间
     */
    inline fun <T> measureTime(
        operation: String,
        block: () -> T,
    ): T {
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            val duration = (System.nanoTime() - start) / 1_000_000L
            logPerformance(operation, duration)
        }
    }

    /**
     * 测量操作执行时间（带 lazy 参数）。
     * params lambda 仅在实际写日志时（达阈值或 debug）才被求值，避免热路径上的字符串拼接。
     */
    inline fun <T> measureTime(
        operation: String,
        params: () -> String,
        block: () -> T,
    ): T {
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            val duration = (System.nanoTime() - start) / 1_000_000L
            logPerformanceLazy(operation, params, duration)
        }
    }

    /**
     * 仅在需要日志时构造完整的 "operation(params)" 字符串。
     */
    @PublishedApi
    internal inline fun logPerformanceLazy(
        operation: String,
        paramsProvider: () -> String,
        duration: Long,
    ) {
        when {
            duration >= VERY_SLOW_OPERATION_THRESHOLD ->
                LOG.warn("VERY SLOW: $operation(${paramsProvider()}) took ${duration}ms")
            duration >= SLOW_OPERATION_THRESHOLD ->
                LOG.info("SLOW: $operation(${paramsProvider()}) took ${duration}ms")
            LOG.isDebugEnabled ->
                LOG.debug("$operation(${paramsProvider()}) took ${duration}ms")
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
