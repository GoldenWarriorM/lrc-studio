package com.lrcstudio.app.ui.editor

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.TextToolbar

/**
 * The menu shown when text of a lyric line is selected.
 *
 * Android answers with the system selection toolbar (`ActionMode`) and adds the
 * extra action to it, so the menu looks and behaves like the platform one. The
 * desktop app draws its own menu, as it has no system text toolbar.
 *
 * @param customLabel label of the extra action, or null when it does not apply.
 * @param onCustomAction run when the extra action is picked.
 */
@Composable
expect fun rememberSelectionToolbar(
    customLabel: String?,
    onCustomAction: () -> Unit
): TextToolbar
