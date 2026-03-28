package ski.chrzanow.foldableprojectview.vcs.git

import com.intellij.openapi.project.Project
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProvider
import ski.chrzanow.foldableprojectview.vcs.VcsIgnoreProviderFactory

class GitIgnoreProviderFactory : VcsIgnoreProviderFactory {
    override fun create(project: Project): VcsIgnoreProvider = GitIgnoreProvider(project)
}
