package ski.chrzanow.foldableprojectview.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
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

    fun reindexAll() = providers.forEach { it.reindex() }

    override fun dispose() {
        providers.forEach { provider ->
            try {
                // 直接调用 dispose()，不用 Disposer.dispose()。
                // Provider 通过 create() 手动实例化，未注册到 Disposer 树，
                // Disposer.dispose() 会将其标记为 root disposable 并在已知情况下可能重复处理。
                provider.dispose()
            } catch (e: Exception) {
                LOG.warn("Failed to dispose VcsIgnoreProvider: ${provider.id}", e)
            }
        }
    }

    private fun discoverProviders(): List<VcsIgnoreProvider> {
        val discovered =
            try {
                EP_NAME.getExtensionList(project)
                    .mapNotNull { factory ->
                        try {
                            factory.create(project).also {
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
