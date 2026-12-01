package app.fernreader

/**
 * F-013 / C-132 (8): where Back goes for a book opened from another app ("Open with").
 *
 * - The book opened from the other app is read and Back leaves the book: back to that app. [Origin.COLD] (this activity
 *   was started for it) finishes the activity; [Origin.WARM] (the app was already running) returns to the library and
 *   moves the app to the back, revealing the calling app.
 * - Once the reader moves on to another book in the app (C-122: a tab switch, a closed tab's neighbour, a book from the
 *   library), Back follows the reader's own way, as for any other book: the tab's link history (the controller, before
 *   this is asked), then the library; only Back from the library leaves to the calling app.
 * - A new open-with starts over.
 *
 * The activity asks [leaveReader] when Back leaves the reader and [backFromLibrary] when the library has nothing left to
 * close. Main thread.
 */
internal class OpenWithBack {
    enum class Origin { NONE, COLD, WARM }

    enum class Action {
        /** Show the library (the activity stays). */
        LIBRARY,
        /** Finish the activity: the calling app shows again. */
        FINISH,
        /** Show the library and move the app's task to the back: the calling app shows again. */
        LIBRARY_AND_BACKGROUND,
    }

    var origin = Origin.NONE
        private set
    /** The reader showed another book after the open-with one: Back goes through the library first. */
    var movedOn = false
        private set

    /** A book opened from another app; [cold]: this activity was started for it. */
    fun openedFromIntent(cold: Boolean) {
        origin = if (cold) Origin.COLD else Origin.WARM
        movedOn = false
    }

    /** A book opened from within the app (library, picker, the tab switcher, a closed tab's neighbour). */
    fun openedInApp() {
        if (origin != Origin.NONE) movedOn = true
    }

    /** Back leaves the reader (its own history is empty). */
    fun leaveReader(): Action = when {
        origin == Origin.NONE || movedOn -> Action.LIBRARY
        origin == Origin.COLD -> Action.FINISH
        else -> { origin = Origin.NONE; Action.LIBRARY_AND_BACKGROUND }
    }

    /**
     * Back on the library with nothing of its own to close, after an open-with the reader moved on from: back to the
     * calling app, [Action.FINISH] for a COLD open, [Action.LIBRARY_AND_BACKGROUND] for a WARM one (the library is already
     * shown; the task goes to the back). Null otherwise: the system's Back, as without an open-with.
     */
    fun backFromLibrary(): Action? {
        if (origin == Origin.NONE || !movedOn) return null
        val o = origin
        origin = Origin.NONE; movedOn = false
        return if (o == Origin.COLD) Action.FINISH else Action.LIBRARY_AND_BACKGROUND
    }
}
