package ski.chrzanow.foldableprojectview.vcs.svn

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListListener
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.taggedLogger
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Subversion 忽略 Provider。
 *
 * 与 Git/Hg 的原生解析路径不同，SVN 的 ignore 信息分散在：
 * - 工作副本元数据 .svn/wc.db（SQLite）中的 svn:ignore 属性
 * - ~/.subversion/config 的 [miscellany] global-ignores
 * 直接解析这些来源需引入 SQLite 依赖且复杂度高，因此本实现采用委托策略：
 * - 通过 .svn 目录探测识别 SVN 工作副本，从而"占用"VcsIgnoreProvider 槽位
 * - isIgnored() 委托给 IDE 内置 Subversion 插件维护的 ChangeListManager
 * - 维护本插件层 LRU 缓存，减少对 ChangeListManager 的重复查询
 * - 监听 ChangeListListener，状态变化时清缓存并防抖通知 UI 刷新
 *
 * 与"裸 fallback"路径的差别：
 * - 提供独立 LRU 缓存层，重复查询同一文件 O(1)
 * - 触发的刷新经过 500ms 防抖，避免高频 VCS 事件抖动
 * - 失败 / 异常都打 [FPV:svn] 标签日志，便于诊断
 */
class SvnIgnoreProvider(private val project: Project) : VcsIgnoreProvider {
    override val id = "svn"
    override val displayName = "Subversion"

    companion object {
        private val LOG = taggedLogger<SvnIgnoreProvider>("svn")
    }

    @Volatile private var available: Boolean? = null

    @Volatile private var disposed = false

    @Volatile private var svnRoot: File? = null

    private val ignoredCache = LRUCache<String, Boolean>(maxSize = 5000)

    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val notifyTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val notifyDebounceMs = 500L

    // 上次 changeListUpdateDone 时的 ignored 路径集合；ChangeListManager 每次保存文件都会回调，
    // 仅在集合真正变化时才清缓存并通知，避免每次保存都触发整棵项目树重建
    private val lastIgnoredPaths = AtomicReference<Set<String>>(emptySet())

    init {
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                svnRoot = project.basePath?.let { findSvnRoot(File(it)) }
                available = svnRoot != null
                if (available == true) {
                    LOG.info("Initialized for project '${project.name}', svn root=${svnRoot?.absolutePath}")
                    notifyChanged()
                } else {
                    LOG.info("No .svn found for project '${project.name}', provider stays unavailable")
                }
            } catch (e: Exception) {
                LOG.warn("Failed to initialize for project '${project.name}'", e)
            }
        }
        attachChangeListListener()
    }

    override fun isAvailable(): Boolean = available == true

    override fun isIgnored(file: VirtualFile): Boolean {
        if (disposed || project.isDisposed || available != true) return false
        ignoredCache.get(file.path)?.let { return it }
        val ignored =
            try {
                ChangeListManager.getInstance(project).isIgnoredFile(file)
            } catch (e: Throwable) {
                LOG.debug("ChangeListManager.isIgnoredFile threw for ${file.path}", e)
                false
            }
        ignoredCache.put(file.path, ignored)
        return ignored
    }

    override fun reindex() {
        ignoredCache.clear()
        notifyChangedDebounced()
    }

    override fun dispose() {
        disposed = true
        notifyTaskRef.getAndSet(null)?.cancel(false)
        ignoredCache.clear()
        LOG.info("Disposed for project '${project.name}'")
    }

    /**
     * SVN 1.7+ 仅在工作副本根目录有 .svn；老版本则每级目录都有。
     * 自下而上查找首个 .svn 目录即可统一处理两种布局。
     */
    private fun findSvnRoot(start: File): File? =
        generateSequence(start) { it.parentFile }
            .firstOrNull { File(it, ".svn").isDirectory }

    private fun attachChangeListListener() {
        try {
            ChangeListManager.getInstance(project).addChangeListListener(
                object : ChangeListListener {
                    override fun changeListUpdateDone() {
                        if (disposed || available != true) return
                        val ignoredPaths =
                            ChangeListManager.getInstance(project).ignoredFilePaths.mapTo(hashSetOf()) { it.path }
                        if (lastIgnoredPaths.getAndSet(ignoredPaths) == ignoredPaths) return
                        // ignored 集合已变化，本层缓存过期；下次查询会重新读取
                        ignoredCache.clear()
                        notifyChangedDebounced()
                    }
                },
                this,
            )
        } catch (e: Throwable) {
            LOG.warn("Failed to attach ChangeListListener", e)
        }
    }

    private fun notifyChangedDebounced() {
        notifyTaskRef.getAndSet(
            scheduler.schedule({ notifyChanged() }, notifyDebounceMs, TimeUnit.MILLISECONDS),
        )?.cancel(false)
    }

    private fun notifyChanged() {
        if (disposed || project.isDisposed) return
        project.messageBus
            .syncPublisher(IgnoreRulesChangedListener.TOPIC)
            .onIgnoreRulesChanged()
    }
}
