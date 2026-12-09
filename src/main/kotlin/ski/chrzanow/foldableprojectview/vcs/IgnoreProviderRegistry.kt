package ski.chrzanow.foldableprojectview.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile
import ski.chrzanow.foldableprojectview.utils.taggedLogger

@Service(Service.Level.PROJECT)
class IgnoreProviderRegistry(private val project: Project) : Disposable {
    companion object {
        private val LOG = taggedLogger<IgnoreProviderRegistry>("vcs.registry")

        val EP_NAME: ExtensionPointName<VcsIgnoreProviderFactory> =
            ExtensionPointName.create("ski.chrzanow.foldableprojectviewfix.vcsIgnoreProvider")

        fun getInstance(project: Project): IgnoreProviderRegistry =
            project.getService(IgnoreProviderRegistry::class.java)
    }

    private val providers: List<VcsIgnoreProvider> by lazy { discoverProviders() }

    fun isIgnored(file: VirtualFile): Boolean {
        var hasActive = false
        for (provider in providers) {
            if (provider.isAvailable()) {
                hasActive = true
                if (provider.isIgnored(file)) return true
            }
        }
        return !hasActive && ChangeListManager.getInstance(project).isIgnoredFile(file)
    }

    fun hasActiveProvider(): Boolean = providers.any { it.isAvailable() }

    /**
     * Provider 已在创建时注册为本服务的 Disposer 子节点，由 Disposer 在本服务销毁前统一释放；
     * 其内部以 provider 为父节点挂载的 MessageBus 连接 / ChangeListListener 也随之解除。
     */
    override fun dispose() = Unit

    private fun discoverProviders(): List<VcsIgnoreProvider> {
        val discovered =
            try {
                EP_NAME.getExtensionList(project)
                    .mapNotNull { factory ->
                        try {
                            factory.create(project).also {
                                // 服务已销毁时（项目关闭途中首次访问）tryRegister 失败，立即释放避免泄漏
                                if (!Disposer.tryRegister(this, it)) {
                                    Disposer.dispose(it)
                                }
                                LOG.info("Registered VcsIgnoreProvider: ${it.id} (${it.displayName})")
                            }
                        } catch (e: Exception) {
                            LOG.warn("Failed to create VcsIgnoreProvider via ${factory::class.simpleName}", e)
                            null
                        }
                    }
            } catch (e: Exception) {
                LOG.warn("Failed to discover VcsIgnoreProvider extensions", e)
                emptyList()
            }
        if (discovered.isEmpty()) {
            LOG.info("No VcsIgnoreProvider registered, will fall back to ChangeListManager.isIgnoredFile()")
        }
        return discovered
    }
}
