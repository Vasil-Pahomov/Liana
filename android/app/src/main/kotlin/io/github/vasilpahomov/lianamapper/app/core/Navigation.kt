package io.github.vasilpahomov.lianamapper.app.core

/** The screens of the app. Navigation is state in [MapperViewModel]; the activity renders the top one. */
sealed interface Screen {
    /** units, the demo, saved sessions; the root */
    data object Connect : Screen

    /** the session with a unit or the demo: aiming, stations, guidance */
    data object Capture : Screen

    /** a map in 3D */
    data class Viewer(val source: ViewerSource) : Screen
}

/** What the viewer shows. */
sealed interface ViewerSource {
    /** the model of the session in progress; it follows every new station */
    data object Live : ViewerSource

    /** a stored session, read only */
    data class Saved(val unit: String, val name: String) : ViewerSource

    /** the map file stored in a unit, fetched over the network */
    data class UnitMap(val unit: String, val address: String) : ViewerSource
}

/** A back stack that is never empty: [Screen.Connect] at the bottom. Immutable. */
class BackStack private constructor(val screens: List<Screen>) {
    val top: Screen get() = screens.last()

    val canGoBack: Boolean get() = screens.size > 1

    /** [screen] on top; a screen that is in the stack already is brought up, and what was above it dropped. */
    fun push(screen: Screen): BackStack {
        val at = screens.indexOf(screen)
        return if (at >= 0) BackStack(screens.subList(0, at + 1).toList()) else BackStack(screens + screen)
    }

    /** Without the top screen; the root stays. */
    fun pop(): BackStack = if (canGoBack) BackStack(screens.dropLast(1)) else this

    /** Back to the root. */
    fun reset(): BackStack = ROOT

    /** Without the screens that match [predicate]; the root stays whatever it says. */
    fun without(predicate: (Screen) -> Boolean): BackStack {
        val kept = screens.filterIndexed { i, s -> i == 0 || !predicate(s) }
        return if (kept.size == screens.size) this else BackStack(kept)
    }

    override fun equals(other: Any?): Boolean = other is BackStack && other.screens == screens
    override fun hashCode(): Int = screens.hashCode()
    override fun toString(): String = screens.joinToString(" > ")

    companion object {
        val ROOT = BackStack(listOf(Screen.Connect))
    }
}
