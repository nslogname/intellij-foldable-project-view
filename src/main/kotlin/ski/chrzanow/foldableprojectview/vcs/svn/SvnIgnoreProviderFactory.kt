package ski.chrzanow.foldableprojectview.vcs.svn

import com.intellij.openapi.project.Project
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProviderFactory

class SvnIgnoreProviderFactory : VcsIgnoreProviderFactory {
    override fun create(project: Project): VcsIgnoreProvider = SvnIgnoreProvider(project)
}
