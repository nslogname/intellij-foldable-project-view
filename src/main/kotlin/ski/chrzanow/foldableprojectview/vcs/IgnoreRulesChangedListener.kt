package ski.chrzanow.foldableprojectview.vcs

import com.intellij.util.messages.Topic

fun interface IgnoreRulesChangedListener {
    fun onIgnoreRulesChanged()

    companion object {
        @Topic.ProjectLevel
        val TOPIC: Topic<IgnoreRulesChangedListener> =
            Topic.create("foldable.ignoreRulesChanged", IgnoreRulesChangedListener::class.java)
    }
}
