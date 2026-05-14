package ski.chrzanow.foldableprojectview.vcs.hg

import com.intellij.openapi.project.Project
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProviderFactory

class MercurialIgnoreProviderFactory : VcsIgnoreProviderFactory {
    override fun create(project: Project): VcsIgnoreProvider = MercurialIgnoreProvider(project)
}
