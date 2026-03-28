package ski.chrzanow.foldableprojectview.vcs

import com.intellij.openapi.Disposable
import com.intellij.openapi.vfs.VirtualFile

interface VcsIgnoreProvider : Disposable {
    val id: String
    val displayName: String

    fun isAvailable(): Boolean

    fun isIgnored(file: VirtualFile): Boolean

    fun reindex()
}
