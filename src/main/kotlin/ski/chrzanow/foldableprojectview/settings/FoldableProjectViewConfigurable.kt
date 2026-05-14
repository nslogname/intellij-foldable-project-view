package ski.chrzanow.foldableprojectview.settings

import com.intellij.ide.projectView.impl.AbstractProjectTreeStructure
import com.intellij.ide.projectView.impl.ProjectViewPane
import com.intellij.openapi.components.service
import com.intellij.openapi.observable.properties.PropertyGraph
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.tree.TreeUtil
import ski.chrzanow.foldableprojectview.FoldableProjectViewBundle.message
import ski.chrzanow.foldableprojectview.projectView.FoldableTreeStructureProviderImpl
import javax.swing.BorderFactory.createEmptyBorder

class FoldableProjectViewConfigurable(private val project: Project) : SearchableConfigurable {
    private val settings = project.service<FoldableProjectSettings>()
    private val propertyGraph = PropertyGraph()
    private val foldingEnabledProperty = propertyGraph.lazyProperty { settings.foldingEnabled }
    private val foldDirectoriesProperty = propertyGraph.lazyProperty { settings.foldDirectories }
    private val foldIgnoredFilesProperty = propertyGraph.lazyProperty { settings.foldIgnoredFiles }
    private val foldUntrackedFilesProperty = propertyGraph.lazyProperty { settings.foldUntrackedFiles }
    private val hideEmptyGroupsProperty = propertyGraph.lazyProperty { settings.hideEmptyGroups }
    private val hideAllGroupsProperty = propertyGraph.lazyProperty { settings.hideAllGroups }
    private val caseInsensitiveProperty = propertyGraph.lazyProperty { settings.caseInsensitive }
    private val foldInAllDirectoriesProperty = propertyGraph.lazyProperty { settings.foldInAllDirectories }
    private val patternsProperty = propertyGraph.lazyProperty { settings.patterns ?: "" }
    private val previewProviderDisposable =
        Disposer.newDisposable("Foldable Project View Preview Provider")
    private var previewProviderDisposed = false

    private val settingsPanel by lazy {
        panel {
            group(message("foldableProjectView.name")) {
                row {
                    checkBox(message("foldableProjectView.settings.foldingEnabled"))
                        .bindSelected(settings::foldingEnabled)
                        .comment(message("foldableProjectView.settings.foldingEnabled.comment"))
                        .onChanged { checkbox ->
                            val enabled = checkbox.isSelected
                            foldingEnabledProperty.set(enabled)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.foldDirectories"))
                        .bindSelected(settings::foldDirectories)
                        .comment(message("foldableProjectView.settings.foldDirectories.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            foldDirectoriesProperty.set(checkbox.isSelected)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.foldIgnoredFiles"))
                        .bindSelected(settings::foldIgnoredFiles)
                        .comment(message("foldableProjectView.settings.foldIgnoredFiles.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            foldIgnoredFilesProperty.set(checkbox.isSelected)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.foldUntrackedFiles"))
                        .bindSelected(settings::foldUntrackedFiles)
                        .comment(message("foldableProjectView.settings.foldUntrackedFiles.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            foldUntrackedFilesProperty.set(checkbox.isSelected)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.hideEmptyGroups"))
                        .bindSelected(settings::hideEmptyGroups)
                        .comment(message("foldableProjectView.settings.hideEmptyGroups.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            hideEmptyGroupsProperty.set(checkbox.isSelected)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.hideAllGroups"))
                        .bindSelected(settings::hideAllGroups)
                        .comment(message("foldableProjectView.settings.hideAllGroups.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            hideAllGroupsProperty.set(checkbox.isSelected)
                        }

                    contextHelp(
                        message("foldableProjectView.settings.hideAllGroups.help.description"),
                        message("foldableProjectView.settings.hideAllGroups.help"),
                    )
                }

                row {
                    checkBox(message("foldableProjectView.settings.caseInsensitive"))
                        .bindSelected(settings::caseInsensitive)
                        .comment(message("foldableProjectView.settings.caseInsensitive.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            caseInsensitiveProperty.set(checkbox.isSelected)
                        }
                }

                row {
                    checkBox(message("foldableProjectView.settings.foldInAllDirectories"))
                        .bindSelected(settings::foldInAllDirectories)
                        .comment(message("foldableProjectView.settings.foldInAllDirectories.comment"))
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { checkbox ->
                            foldInAllDirectoriesProperty.set(checkbox.isSelected)
                        }
                }
            }

            group(message("foldableProjectView.settings.foldingRules")) {
                row {
                    expandableTextField()
                        .bindText({ settings.patterns ?: "" }, { settings.patterns = it })
                        .comment(message("foldableProjectView.settings.patterns.comment"))
                        .resizableColumn()
                        .applyToComponent {
                            emptyText.text = message("foldableProjectView.settings.patterns")
                        }
                        .enabledIf(foldingEnabledProperty)
                        .onChanged { textField ->
                            patternsProperty.set(textField.text)
                        }
                }
            }
        }
    }
    private val projectViewLazy =
        lazy {
            object : ProjectViewPane(project) {
                override fun enableDnD() = Unit

                override fun createStructure() =
                    object : AbstractProjectTreeStructure(project) {
                        override fun getProviders() =
                            try {
                                listOf(
                                    FoldableTreeStructureProviderImpl(
                                        project,
                                        parentDisposable = previewProviderDisposable,
                                        registerListeners = false,
                                        refreshProjectViewAction = {
                                            updateFromRoot(true)
                                        },
                                    ).apply {
                                        propertyGraph.afterPropagation {
                                            if (!previewProviderDisposed) {
                                                updateFromRoot(true)
                                            }
                                        }
                                        withState(
                                            FoldableProjectState.fromGraphProperties(
                                                foldingEnabledProperty,
                                                foldDirectoriesProperty,
                                                foldIgnoredFilesProperty,
                                                foldUntrackedFilesProperty,
                                                hideEmptyGroupsProperty,
                                                hideAllGroupsProperty,
                                                caseInsensitiveProperty,
                                                foldInAllDirectoriesProperty,
                                                patternsProperty,
                                            ),
                                        )
                                    },
                                )
                            } catch (_: Exception) {
                                // Return empty list if provider creation fails (e.g., in headless environment)
                                emptyList()
                            }
                    }
            }
        }
    private val projectView by projectViewLazy

    companion object {
        const val ID = "ski.chrzanow.foldableprojectview.options.FoldableProjectViewConfigurable"
    }

    override fun getId() = ID

    override fun getDisplayName() = message("foldableProjectView.name")

    override fun createComponent() =
        if (project.isDefault) {
            settingsPanel.apply {
                border = createEmptyBorder(10, 10, 10, 10)
            }
        } else {
            OnePixelSplitter(.3f).apply {
                firstComponent =
                    settingsPanel.apply {
                        border = createEmptyBorder(10, 10, 10, 30)
                    }
                secondComponent =
                    projectView.createComponent().apply {
                        border = createEmptyBorder()
                    }
                TreeUtil.promiseExpand(projectView.tree, 2)
            }
        }

    override fun isModified() = settingsPanel.isModified()

    override fun reset() {
        settingsPanel.reset()
        foldingEnabledProperty.set(settings.foldingEnabled)
        foldDirectoriesProperty.set(settings.foldDirectories)
        foldIgnoredFilesProperty.set(settings.foldIgnoredFiles)
        foldUntrackedFilesProperty.set(settings.foldUntrackedFiles)
        hideEmptyGroupsProperty.set(settings.hideEmptyGroups)
        hideAllGroupsProperty.set(settings.hideAllGroups)
        caseInsensitiveProperty.set(settings.caseInsensitive)
        foldInAllDirectoriesProperty.set(settings.foldInAllDirectories)
        patternsProperty.set(settings.patterns ?: "")
    }

    override fun disposeUIResources() {
        if (projectViewLazy.isInitialized()) {
            Disposer.dispose(projectView)
        }
        if (!previewProviderDisposed) {
            previewProviderDisposed = true
            Disposer.dispose(previewProviderDisposable)
        }
    }

    override fun apply() {
        val updated = isModified

        settingsPanel.apply()
        if (updated) {
            project.messageBus
                .syncPublisher(FoldableProjectSettingsListener.TOPIC)
                .settingsChanged(settings)
        }
    }
}
