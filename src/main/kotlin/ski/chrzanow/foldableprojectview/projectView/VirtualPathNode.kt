package ski.chrzanow.foldableprojectview.projectView

import com.intellij.icons.AllIcons
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

class VirtualPathNode(
    project: Project,
    virtualFile: VirtualFile,
    settings: ViewSettings?,
    private val subChildren: Collection<AbstractTreeNode<*>>,
) : ProjectViewNode<VirtualFile>(project, virtualFile, settings) {
    override fun getChildren(): Collection<AbstractTreeNode<*>> = subChildren

    override fun update(presentation: PresentationData) {
        presentation.presentableText = value?.name ?: ""
        presentation.setIcon(AllIcons.Nodes.Folder)
    }

    override fun contains(file: VirtualFile): Boolean =
        subChildren.any { it is ProjectViewNode<*> && it.contains(file) }
}
