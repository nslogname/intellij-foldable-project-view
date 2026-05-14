package ski.chrzanow.foldableprojectview.actionSystem

import com.intellij.openapi.actionSystem.ToggleOptionAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import java.util.function.Function

/**
 * Toggle Action 通用基类：将"读取/写入指定布尔设置项 → 广播设置变更"流程模板化。
 * 子类只需提供 getter/setter 即可。
 */
abstract class AbstractFoldToggleAction(
    getProperty: (FoldableProjectSettings) -> Boolean,
    setProperty: (FoldableProjectSettings, Boolean) -> Unit,
) : DumbAware, ToggleOptionAction(
        Function { event ->
            object : Option {
                private val project = event.project
                private val settings = project?.service<FoldableProjectSettings>()

                override fun isSelected() = settings?.let(getProperty) ?: false

                override fun setSelected(selected: Boolean) {
                    val p = project ?: return
                    val s = settings ?: return
                    if (selected == getProperty(s)) return
                    setProperty(s, selected)
                    p.messageBus
                        .syncPublisher(FoldableProjectSettingsListener.TOPIC)
                        .settingsChanged(s)
                }
            }
        },
    )
