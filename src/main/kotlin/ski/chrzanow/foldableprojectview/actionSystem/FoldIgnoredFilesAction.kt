package ski.chrzanow.foldableprojectview.actionSystem

import com.intellij.openapi.actionSystem.ToggleOptionAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import java.util.function.Function

class FoldIgnoredFilesAction : DumbAware, ToggleOptionAction(
    Function {
        object : Option {
            private val project = it.project
            private val settings = project?.service<FoldableProjectSettings>()

            override fun isSelected() = settings?.foldIgnoredFiles ?: false

            override fun setSelected(selected: Boolean) {
                val p = project ?: return
                val s = settings ?: return
                if (selected == s.foldIgnoredFiles) return
                s.foldIgnoredFiles = selected
                p.messageBus
                    .syncPublisher(FoldableProjectSettingsListener.TOPIC)
                    .settingsChanged(s)
            }
        }
    },
)
