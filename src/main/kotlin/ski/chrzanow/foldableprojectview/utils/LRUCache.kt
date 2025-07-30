package ski.chrzanow.foldableprojectview.utils

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 线程安全的 LRU 缓存实现
 * 用于缓存文件忽略状态，避免重复计算
 */
class LRUCache<K, V>(private val maxSize: Int = 1000) {
    
    private val cache = ConcurrentHashMap<K, Node<K, V>>()
    private val lock = ReentrantReadWriteLock()
    
    // 双向链表节点
    private class Node<K, V>(
        val key: K,
        var value: V,
        var prev: Node<K, V>? = null,
        var next: Node<K, V>? = null
    )
    
    // 头尾哨兵节点
    private val head = Node<K, V>(null as K, null as V)
    private val tail = Node<K, V>(null as K, null as V)
    
    init {
        head.next = tail
        tail.prev = head
    }
    
    /**
     * 获取缓存值
     */
    fun get(key: K): V? {
        return lock.read {
            cache[key]?.let { node ->
                // 移动到头部（最近使用）
                moveToHead(node)
                node.value
            }
        }
    }
    
    /**
     * 设置缓存值
     */
    fun put(key: K, value: V) {
        lock.write {
            cache[key]?.let { existingNode ->
                // 更新现有节点
                existingNode.value = value
                moveToHead(existingNode)
                return
            }
            
            // 创建新节点
            val newNode = Node(key, value)
            cache[key] = newNode
            addToHead(newNode)
            
            // 检查是否超过容量
            if (cache.size > maxSize) {
                val tailNode = removeTail()
                tailNode?.let { cache.remove(it.key) }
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
    
    /**
     * 获取缓存大小
     */
    fun size(): Int = cache.size
    
    /**
     * 检查是否包含键
     */
    fun containsKey(key: K): Boolean = cache.containsKey(key)
    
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
