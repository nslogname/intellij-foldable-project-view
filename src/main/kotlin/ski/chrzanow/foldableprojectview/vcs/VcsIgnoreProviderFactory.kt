package ski.chrzanow.foldableprojectview.vcs

import com.intellij.openapi.project.Project

interface VcsIgnoreProviderFactory {
    fun create(project: Project): VcsIgnoreProvider
}
