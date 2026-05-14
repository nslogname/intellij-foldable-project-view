package ski.chrzanow.foldableprojectview.actionSystem

class FoldRootFilesAction : AbstractFoldToggleAction(
    getProperty = { it.foldingEnabled },
    setProperty = { settings, value -> settings.foldingEnabled = value },
)
