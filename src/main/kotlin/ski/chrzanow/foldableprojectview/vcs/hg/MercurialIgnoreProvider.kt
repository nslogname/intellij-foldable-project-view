package ski.chrzanow.foldableprojectview.vcs.hg

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.MessageBusConnection
import ski.chrzanow.foldableprojectview.utils.LRUCache
import ski.chrzanow.foldableprojectview.utils.PathUtils
import ski.chrzanow.foldableprojectview.utils.taggedLogger
import ski.chrzanow.foldableprojectview.vcs.IgnoreRulesChangedListener
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Mercurial (.hgignore) 原生解析 Provider。
 *
 * 与 [GitIgnoreProvider] 的设计同构：
 * - 后台线程探测 .hg 目录与加载 .hgignore，避免阻塞 EDT；
 * - LRU 缓存 + snapshot 版本号控制并发写回；
 * - VFS 监听 .hgignore 变更后做防抖 reload；
 * - dispose 时清理监听与缓存。
 *
 * 当前不处理：
 * - subinclude / include 指令引用的额外 ignore 文件
 * - `.hg/hgrc` 中 `[ui] ignore.path` 配置的全局 / 仓库级附加 ignore 文件
 *   （上述场景非常罕见，可后续按需补充）
 */
class MercurialIgnoreProvider(private val project: Project) : VcsIgnoreProvider {
    override val id = "mercurial"
    override val displayName = "Mercurial (.hgignore)"

    companion object {
        private val LOG = taggedLogger<MercurialIgnoreProvider>("hg")
    }

    private data class RulesSnapshot(val rules: List<MercurialIgnoreRule>, val version: Long)

    @Volatile
    private var rulesSnapshot = RulesSnapshot(emptyList(), 0L)
    private val ignoredCache = LRUCache<String, Boolean>(maxSize = 5000)

    @Volatile private var fileListenerConnection: MessageBusConnection? = null
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private val debounceTaskRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val debounceDelayMs = 300L
    private val rebuildToken = AtomicLong(0)
    private val rebuildLock = Any()

    @Volatile private var disposed = false

    @Volatile private var available: Boolean? = null

    @Volatile private var hgRoot: File? = null

    // VFS 监听器在每次事件中比较的 .hgignore 路径常量，避免热路径上重复字符串拼接
    @Volatile private var hgignoreFilePath: String? = null

    init {
        setupFileListener()
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                val root = project.basePath?.let { findHgRoot(File(it)) }
                hgRoot = root
                hgignoreFilePath = root?.let { "${it.absolutePath}/.hgignore" }
                available = root != null
                if (root != null) {
                    LOG.info("Initialized for project '${project.name}', hg root=${root.absolutePath}")
                    val token = rebuildToken.incrementAndGet()
                    if (rebuildRules(token)) notifyChanged()
                } else {
                    LOG.info("No .hg found for project '${project.name}', provider stays unavailable")
                }
            } catch (e: Exception) {
                LOG.warn("Failed to initialize for project '${project.name}'", e)
            }
        }
    }

    override fun isAvailable(): Boolean = available == true

    override fun isIgnored(file: VirtualFile): Boolean {
        if (disposed || project.isDisposed || available != true) return false
        val rootPath = hgRoot?.absolutePath ?: return false
        val relPath = PathUtils.relativizePath(file.path, rootPath) ?: return false
        if (relPath.isEmpty()) return false
        ignoredCache.get(file.path)?.let { return it }
        val snapshot = rulesSnapshot
        val ignored = snapshot.rules.any { it.matches(relPath) }
        // 仅当 snapshot 仍是当前版本时写回缓存，避免脏写
        if (rulesSnapshot.version == snapshot.version) {
            ignoredCache.put(file.path, ignored)
        }
        return ignored
    }

    override fun reindex() {
        AppExecutorUtil.getAppExecutorService().execute {
            val token = rebuildToken.incrementAndGet()
            if (rebuildRules(token)) notifyChanged()
        }
    }

    override fun dispose() {
        disposed = true
        debounceTaskRef.getAndSet(null)?.cancel(false)
        fileListenerConnection?.disconnect()
        fileListenerConnection = null
        ignoredCache.clear()
        rulesSnapshot = RulesSnapshot(emptyList(), rulesSnapshot.version + 1)
        LOG.info("Disposed for project '${project.name}'")
    }

    private fun findHgRoot(start: File): File? =
        generateSequence(start) { it.parentFile }
            .firstOrNull { File(it, ".hg").isDirectory }

    private fun rebuildRules(token: Long): Boolean {
        if (disposed || project.isDisposed || rebuildToken.get() != token) return false
        val rules = loadHgignoreRules()
        val newVersion: Long
        synchronized(rebuildLock) {
            if (disposed || project.isDisposed || rebuildToken.get() != token) return false
            newVersion = rulesSnapshot.version + 1
            rulesSnapshot = RulesSnapshot(rules, newVersion)
            ignoredCache.clear()
        }
        val isFirstBuild = newVersion == 1L
        if (isFirstBuild) {
            LOG.info("Initial rules loaded v$newVersion: ${rules.size} rules from .hgignore")
        } else if (LOG.isDebugEnabled) {
            LOG.debug("Rebuilt rules v$newVersion: ${rules.size} rules")
        }
        return true
    }

    private fun loadHgignoreRules(): List<MercurialIgnoreRule> {
        val root = hgRoot ?: return emptyList()
        val hgignoreVf =
            VirtualFileManager.getInstance()
                .findFileByUrl("file://${root.absolutePath}/.hgignore") ?: return emptyList()
        if (!hgignoreVf.exists() || hgignoreVf.isDirectory) return emptyList()
        return try {
            val content =
                ApplicationManager.getApplication().runReadAction(
                    Computable {
                        String(hgignoreVf.contentsToByteArray(), Charsets.UTF_8)
                    },
                )
            parseHgignoreContent(content)
        } catch (e: Exception) {
            LOG.warn("Failed to load .hgignore: ${hgignoreVf.path}", e)
            emptyList()
        }
    }

    private fun parseHgignoreContent(content: String): List<MercurialIgnoreRule> {
        val rules = mutableListOf<MercurialIgnoreRule>()
        // hg .hgignore 默认语法是 regexp（不是 glob），与 .gitignore 不同
        var currentSyntax = MercurialIgnoreRule.Syntax.REGEXP
        content.lines().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            if (line.startsWith("syntax:", ignoreCase = true)) {
                currentSyntax =
                    when (line.substringAfter(':').trim().lowercase()) {
                        "glob" -> MercurialIgnoreRule.Syntax.GLOB
                        "regexp", "regex" -> MercurialIgnoreRule.Syntax.REGEXP
                        else -> currentSyntax
                    }
                return@forEachIndexed
            }
            try {
                rules.add(MercurialIgnoreRule.parse(line, currentSyntax))
            } catch (e: Exception) {
                // 单行规则编译失败不影响其它规则；带行号 + 内容 + 当前 syntax 给用户足够诊断信息
                LOG.warn(
                    "Failed to parse .hgignore line ${index + 1} (syntax=$currentSyntax): \"$line\"",
                    e,
                )
            }
        }
        return rules
    }

    private fun setupFileListener() {
        val connection = project.messageBus.connect(this)
        connection.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (disposed) return
                    // hgignoreFilePath 在 hgRoot 设定时一并初始化，避免每次事件做字符串拼接
                    val target = hgignoreFilePath ?: return
                    if (events.any { it.path == target }) {
                        debounceTaskRef.getAndSet(
                            scheduler.schedule({ reindex() }, debounceDelayMs, TimeUnit.MILLISECONDS),
                        )?.cancel(false)
                    }
                }
            },
        )
        fileListenerConnection = connection
    }

    private fun notifyChanged() {
        if (disposed || project.isDisposed) return
        project.messageBus
            .syncPublisher(IgnoreRulesChangedListener.TOPIC)
            .onIgnoreRulesChanged()
    }
}
