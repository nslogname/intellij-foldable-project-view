package ski.chrzanow.foldableprojectview.utils

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write

/**
 * 线程安全的 LRU 缓存实现
 * 用于缓存文件忽略状态，避免重复计算
 * 优化版本：减少锁竞争，提升并发性能
 */
class LRUCache<K, V>(private val maxSize: Int = 1000) {
    private val cache = ConcurrentHashMap<K, DataNode<K, V>>()
    private val lock = ReentrantReadWriteLock()

    // 数据节点（存储在HashMap中）
    private class DataNode<K, V>(
        val key: K,
        var value: V,
    ) : Node<K, V>()

    // 哨兵节点（仅用于链表头尾）
    private class SentinelNode<K, V> : Node<K, V>()

    // 基础节点类
    private abstract class Node<K, V> {
        var prev: Node<K, V>? = null
        var next: Node<K, V>? = null
    }

    // 头尾哨兵节点
    private val head = SentinelNode<K, V>()
    private val tail = SentinelNode<K, V>()

    init {
        head.next = tail
        tail.prev = head
    }

    /**
     * 获取缓存值
     * 优化版本：先尝试无锁读取，减少锁竞争
     */
    fun get(key: K): V? {
        // 先尝试无锁读取
        val node = cache[key]
        if (node != null) {
            // 只有在需要移动节点时才获取写锁
            if (node.next != tail) {
                lock.write {
                    // 双重检查，防止并发修改
                    cache[key]?.let { currentNode ->
                        moveToHead(currentNode)
                    }
                }
            }
            return node.value
        }

        return null
    }

    /**
     * 设置缓存值
     */
    fun put(
        key: K,
        value: V,
    ) {
        lock.write {
            cache[key]?.let { existingNode ->
                // 更新现有节点
                existingNode.value = value
                moveToHead(existingNode)
                return
            }

            // 创建新节点
            val newNode = DataNode(key, value)
            cache[key] = newNode
            addToHead(newNode)

            // 检查是否超过容量
            if (cache.size > maxSize) {
                val tailNode = removeTail()
                if (tailNode is DataNode) {
                    cache.remove(tailNode.key)
                }
            }
        }
    }

    /**
     * 移除缓存项
     */
    fun remove(key: K): V? {
        return lock.write {
            cache.remove(key)?.let { node ->
                removeNode(node)
                node.value
            }
        }
    }

    /**
     * 清空缓存
     */
    fun clear() {
        lock.write {
            cache.clear()
            head.next = tail
            tail.prev = head
        }
    }

    // 私有辅助方法
    private fun addToHead(node: Node<K, V>) {
        node.prev = head
        node.next = head.next
        head.next?.prev = node
        head.next = node
    }

    private fun removeNode(node: Node<K, V>) {
        node.prev?.next = node.next
        node.next?.prev = node.prev
    }

    private fun moveToHead(node: Node<K, V>) {
        removeNode(node)
        addToHead(node)
    }

    private fun removeTail(): Node<K, V>? {
        val lastNode = tail.prev
        return if (lastNode != head) {
            removeNode(lastNode!!)
            lastNode
        } else {
            null
        }
    }
}
