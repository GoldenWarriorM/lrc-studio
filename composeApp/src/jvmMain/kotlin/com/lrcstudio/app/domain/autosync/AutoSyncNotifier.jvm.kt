package com.lrcstudio.app.domain.autosync

actual fun createAutoSyncNotifier(): AutoSyncNotifier = object : AutoSyncNotifier {
    override fun start(text: String) = Unit
    override fun update(text: String, fraction: Float?) = Unit
    override fun finish(title: String, text: String) = Unit
    override fun cancel() = Unit
}
