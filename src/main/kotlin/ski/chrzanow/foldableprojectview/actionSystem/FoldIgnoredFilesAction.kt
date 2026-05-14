package ski.chrzanow.foldableprojectview.actionSystem

class FoldIgnoredFilesAction : AbstractFoldToggleAction(
    getProperty = { it.foldIgnoredFiles },
    setProperty = { settings, value -> settings.foldIgnoredFiles = value },
)
