package ski.chrzanow.foldableprojectview.utils

import com.intellij.openapi.diagnostic.Logger

/**
 * 带 TAG 前缀的日志包装器。
 *
 * 所有输出形如 `[FPV:<tag>] <message>`，便于在 idea.log 中按 `[FPV:` 一次性过滤本插件全部日志，
 * 或按 `[FPV:gitignore]` 等具体子模块定向排查。
 *
 * 用法：
 * ```
 * companion object {
 *     private val LOG = taggedLogger<MyClass>("gitignore")
 * }
 * LOG.warn("rebuild failed", e)
 * ```
 *
 * 设计：
 * - debug() 内部短路 isDebugEnabled，避免无谓的字符串拼接；
 * - info / warn / error 直接拼接 prefix（与原 Logger 用法一致，开销可忽略）；
 * - 委托真实 com.intellij.openapi.diagnostic.Logger，IDE 端的过滤/级别控制不受影响。
 */
class TaggedLogger private constructor(
    @PublishedApi internal val logger: Logger,
    @PublishedApi internal val prefix: String,
) {
    val isDebugEnabled: Boolean get() = logger.isDebugEnabled

    fun debug(message: String) {
        if (logger.isDebugEnabled) logger.debug("$prefix $message")
    }

    fun debug(
        message: String,
        t: Throwable?,
    ) {
        if (logger.isDebugEnabled) logger.debug("$prefix $message", t)
    }

    fun info(message: String) = logger.info("$prefix $message")

    fun info(
        message: String,
        t: Throwable?,
    ) = logger.info("$prefix $message", t)

    fun warn(message: String) = logger.warn("$prefix $message")

    fun warn(
        message: String,
        t: Throwable?,
    ) = logger.warn("$prefix $message", t)

    fun error(message: String) = logger.error("$prefix $message")

    fun error(
        message: String,
        t: Throwable?,
    ) = logger.error("$prefix $message", t)

    companion object {
        /** 全插件共有的根标签，便于统一过滤 */
        const val ROOT_TAG: String = "FPV"

        fun of(
            clazz: Class<*>,
            tag: String,
        ): TaggedLogger = TaggedLogger(Logger.getInstance(clazz), "[$ROOT_TAG:$tag]")
    }
}

/**
 * 顶层语法糖：`taggedLogger<MyClass>("module")`。
 */
inline fun <reified T : Any> taggedLogger(tag: String): TaggedLogger = TaggedLogger.of(T::class.java, tag)
