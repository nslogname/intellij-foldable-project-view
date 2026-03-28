package ski.chrzanow.foldableprojectview.projectView

import com.intellij.icons.AllIcons.General.CollapseComponent
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.projectView.impl.nodes.PsiFileNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.ui.SimpleTextAttributes
import ski.chrzanow.foldableprojectview.FoldableProjectViewBundle

class FoldableProjectViewNode private constructor(
    project: Project,
    settings: ViewSettings?,
    private val hierarchyChildren: Collection<AbstractTreeNode<*>>,
    private val totalCount: Int,
) : ProjectViewNode<String>(project, FoldableProjectViewBundle.message("foldableProjectView.name"), settings) {
    companion object {
        /**
         * foldInAllDirectories=false 时使用：直接传入匹配的 AbstractTreeNode 集合。
         */
        operator fun invoke(
            project: Project,
            settings: ViewSettings?,
            matchedNodes: Set<AbstractTreeNode<*>>,
        ) = FoldableProjectViewNode(project, settings, matchedNodes, matchedNodes.size)

        /**
         * foldInAllDirectories=true 时使用：从 VirtualFile 集合构建路径层级。
         */
        operator fun invoke(
            project: Project,
            settings: ViewSettings?,
            claimedFiles: Set<VirtualFile>,
            moduleRootPath: String,
        ) = FoldableProjectViewNode(
            project,
            settings,
            buildHierarchy(project, claimedFiles, moduleRootPath, settings),
            claimedFiles.size,
        )

        private fun buildHierarchy(
            project: Project,
            files: Set<VirtualFile>,
            rootPath: String,
            settings: ViewSettings?,
        ): List<AbstractTreeNode<*>> {
            val psiManager = PsiManager.getInstance(project)
            val prefix = "$rootPath/"
            // 过滤掉路径不以当前 rootPath 开头的文件，防止 removePrefix 失败导致 segment=""
            val bySegment =
                files
                    .filter { vf -> vf.path.startsWith(prefix) }
                    .groupBy { vf -> vf.path.removePrefix(prefix).substringBefore('/') }
            return bySegment.mapNotNull { (segment, segFiles) ->
                // segment 为空说明路径处理异常，跳过
                if (segment.isEmpty()) return@mapNotNull null
                val directPath = "$rootPath/$segment"
                val direct = segFiles.firstOrNull { it.path == directPath }
                if (direct != null) {
                    // 当前 segment 本身是匹配项 → 真实叶节点
                    createLeafNode(psiManager, project, direct, settings)
                } else {
                    // 当前 segment 是中间目录 → 虚拟路径节点，递归构建子树
                    val intermediateVf =
                        LocalFileSystem.getInstance().findFileByPath(directPath)
                            ?: return@mapNotNull null
                    val subChildren = buildHierarchy(project, segFiles.toSet(), directPath, settings)
                    if (subChildren.isEmpty()) {
                        null
                    } else {
                        VirtualPathNode(project, intermediateVf, settings, subChildren)
                    }
                }
            }
        }

        private fun createLeafNode(
            psiManager: PsiManager,
            project: Project,
            vf: VirtualFile,
            settings: ViewSettings?,
        ): AbstractTreeNode<*>? {
            if (!vf.isValid) return null
            return if (vf.isDirectory) {
                psiManager.findDirectory(vf)?.let { PsiDirectoryNode(project, it, settings) }
            } else {
                psiManager.findFile(vf)?.let { PsiFileNode(project, it, settings) }
            }
        }
    }

    override fun update(presentation: PresentationData) {
        presentation.apply {
            val text = FoldableProjectViewBundle.message("foldableProjectView.node", totalCount)
            val toolTip = hierarchyChildren.mapNotNull { it.name }.joinToString(", ")
            addText(ColoredFragment(text, toolTip, SimpleTextAttributes.GRAY_SMALL_ATTRIBUTES))
            setIcon(CollapseComponent)
        }
    }

    override fun getChildren(): Collection<AbstractTreeNode<*>> = hierarchyChildren

    override fun contains(file: VirtualFile): Boolean =
        hierarchyChildren.any { it is ProjectViewNode<*> && it.contains(file) }
}
