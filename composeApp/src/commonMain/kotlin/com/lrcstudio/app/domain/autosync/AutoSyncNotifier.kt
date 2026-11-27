package com.lrcstudio.app.domain.autosync

/**
 * System notifications for a run that outlives the editor. Android turns the
 * ongoing notification into a foreground service so the process is not killed
 * while the user works elsewhere; desktop does nothing.
 */
interface AutoSyncNotifier {
    /** Shows the ongoing "sync is running" notification and keeps the process alive. */
    fun start(text: String)

    /** Updates the ongoing notification while a run is in flight. */
    fun update(text: String, fraction: Float?)

    /** Replaces the ongoing notification with a finished one. */
    fun finish(title: String, text: String)

    /** Removes the ongoing notification without posting a result. */
    fun cancel()
}

expect fun createAutoSyncNotifier(): AutoSyncNotifier
