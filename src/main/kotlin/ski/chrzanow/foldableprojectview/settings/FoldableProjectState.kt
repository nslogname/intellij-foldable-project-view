package ski.chrzanow.foldableprojectview.settings

import com.intellij.openapi.observable.properties.GraphProperty

interface FoldableProjectState {
    val foldingEnabled: Boolean
    val foldDirectories: Boolean
    val foldIgnoredFiles: Boolean
    val foldUntrackedFiles: Boolean
    val hideEmptyGroups: Boolean
    val hideAllGroups: Boolean
    val caseInsensitive: Boolean
    val foldInAllDirectories: Boolean

    // BaseState.string() 委托底层为 String?；fromGraphProperties 的匿名实现以 String 覆写（合法协变）
    val patterns: String?

    companion object {
        fun fromGraphProperties(
            foldingEnabledProperty: GraphProperty<Boolean>,
            foldDirectoriesProperty: GraphProperty<Boolean>,
            foldIgnoredFilesProperty: GraphProperty<Boolean>,
            foldUntrackedFilesProperty: GraphProperty<Boolean>,
            hideEmptyGroupsProperty: GraphProperty<Boolean>,
            hideAllGroupsProperty: GraphProperty<Boolean>,
            caseInsensitiveProperty: GraphProperty<Boolean>,
            foldInAllDirectoriesProperty: GraphProperty<Boolean>,
            patternsProperty: GraphProperty<String>,
        ) = object : FoldableProjectState {
            override val foldingEnabled: Boolean get() = foldingEnabledProperty.get()
            override val foldDirectories: Boolean get() = foldDirectoriesProperty.get()
            override val foldIgnoredFiles: Boolean get() = foldIgnoredFilesProperty.get()
            override val foldUntrackedFiles: Boolean get() = foldUntrackedFilesProperty.get()
            override val hideEmptyGroups: Boolean get() = hideEmptyGroupsProperty.get()
            override val hideAllGroups: Boolean get() = hideAllGroupsProperty.get()
            override val caseInsensitive: Boolean get() = caseInsensitiveProperty.get()
            override val foldInAllDirectories: Boolean get() = foldInAllDirectoriesProperty.get()
            override val patterns: String get() = patternsProperty.get()
        }
    }
}
