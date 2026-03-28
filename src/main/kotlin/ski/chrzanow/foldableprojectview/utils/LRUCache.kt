package ski.chrzanow.foldableprojectview.utils

import com.github.benmanes.caffeine.cache.Caffeine
import java.util.concurrent.TimeUnit

/**
 * 基于 Caffeine 的高性能 LRU 缓存
 * 替换自定义实现，提供更好的并发性能和更精确的淘汰策略
 */
class LRUCache<K : Any, V : Any>(
    private val maxSize: Int = 1000,
    expireAfterAccessMinutes: Long = 10,
) {
    private val cache =
        Caffeine.newBuilder()
            .maximumSize(maxSize.toLong())
            .expireAfterAccess(expireAfterAccessMinutes, TimeUnit.MINUTES)
            .build<K, V>()

    fun get(key: K): V? {
        return cache.getIfPresent(key)
    }

    fun put(
        key: K,
        value: V,
    ) {
        cache.put(key, value)
    }

    fun remove(key: K) {
        cache.invalidate(key)
    }

    fun clear() {
        cache.invalidateAll()
    }

    fun size(): Long {
        return cache.estimatedSize()
    }
}
