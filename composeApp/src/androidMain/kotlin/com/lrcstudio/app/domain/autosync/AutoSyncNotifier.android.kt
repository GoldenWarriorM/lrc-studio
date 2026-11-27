package com.lrcstudio.app.domain.autosync

import com.lrcstudio.app.util.appContextOrNull

actual fun createAutoSyncNotifier(): AutoSyncNotifier = AndroidAutoSyncNotifier()

/**
 * Routes the run's notification updates to [AutoSyncService]. The context is the
 * application one captured when the app resolved its storage directory, so no
 * activity needs to be alive while the sync finishes in the background.
 */
private class AndroidAutoSyncNotifier : AutoSyncNotifier {

    override fun start(text: String) {
        val context = appContextOrNull() ?: return
        runCatching { AutoSyncService.start(context, text) }
    }

    override fun update(text: String, fraction: Float?) {
        val context = appContextOrNull() ?: return
        AutoSyncService.update(context, text, fraction)
    }

    override fun finish(title: String, text: String) {
        val context = appContextOrNull() ?: return
        runCatching { AutoSyncService.finish(context, title, text) }
    }

    override fun cancel() {
        val context = appContextOrNull() ?: return
        runCatching { AutoSyncService.cancel(context) }
    }
}
