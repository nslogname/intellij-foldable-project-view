package ski.chrzanow.foldableprojectview.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.vfs.VirtualFile

interface VcsIgnoreProvider : Disposable {
    val id: String
    val displayName: String

    fun isAvailable(): Boolean

    fun isIgnored(file: VirtualFile): Boolean

    fun reindex()

    /**
     * 默认空实现：无需清理资源的 provider 可不必覆写。
     */
    override fun dispose() = Unit
}
