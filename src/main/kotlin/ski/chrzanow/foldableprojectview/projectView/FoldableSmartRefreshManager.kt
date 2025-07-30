package ski.chrzanow.foldableprojectview.projectView

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicReference
import java.util.Timer
import java.util.TimerTask

/**
 * 智能刷新管理器，实现防抖机制避免频繁刷新
 */
class FoldableSmartRefreshManager(private val project: Project) {
    
    private val refreshTimer = AtomicReference<Timer?>(null)
    private var refreshCallback: (() -> Unit)? = null
    
    companion object {
        private const val DEBOUNCE_DELAY = 1500L // 1.5秒防抖延迟
        private const val MAX_REFRESH_INTERVAL = 5000L // 最大5秒必须刷新一次
    }
    
    private var lastRefreshTime = 0L
    
    /**
     * 设置刷新回调函数
     */
    fun setRefreshCallback(callback: () -> Unit) {
        this.refreshCallback = callback
    }
    
    /**
     * 请求刷新（带防抖）
     */
    fun requestRefresh() {
        val currentTime = System.currentTimeMillis()
        
        // 如果距离上次刷新超过最大间隔，立即刷新
        if (currentTime - lastRefreshTime > MAX_REFRESH_INTERVAL) {
            executeRefresh()
            return
        }
        
        // 取消之前的定时器
        refreshTimer.get()?.cancel()
        
        // 创建新的防抖定时器
        val newTimer = Timer("FoldableProjectView-SmartRefresh", true)
        refreshTimer.set(newTimer)
        
        newTimer.schedule(object : TimerTask() {
            override fun run() {
                executeRefresh()
            }
        }, DEBOUNCE_DELAY)
    }
    
    /**
     * 立即刷新
     */
    fun immediateRefresh() {
        refreshTimer.get()?.cancel()
        executeRefresh()
    }
    
    /**
     * 执行实际的刷新操作
     */
    private fun executeRefresh() {
        if (project.isDisposed) return
        
        lastRefreshTime = System.currentTimeMillis()
        
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                refreshCallback?.invoke()
            }
        }
    }
    
    /**
     * 清理资源
     */
    fun dispose() {
        refreshTimer.get()?.cancel()
        refreshTimer.set(null)
        refreshCallback = null
    }
}
