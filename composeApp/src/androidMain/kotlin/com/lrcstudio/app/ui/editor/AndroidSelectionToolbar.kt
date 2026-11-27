package com.lrcstudio.app.ui.editor

import android.graphics.Rect as AndroidRect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import com.lrcstudio.app.R
import kotlin.math.roundToInt

@Composable
actual fun rememberSelectionToolbar(
    customLabel: String?,
    onCustomAction: () -> Unit
): TextToolbar {
    val view = LocalView.current
    val label by rememberUpdatedState(customLabel)
    val action by rememberUpdatedState(onCustomAction)
    val toolbar = remember(view) { AndroidSelectionToolbar(view) }
    toolbar.customLabel = { label }
    toolbar.customAction = { action() }
    return toolbar
}

/**
 * The system selection toolbar: a floating [ActionMode] inflated from
 * `res/menu/text_selection.xml`, so it keeps the platform look while carrying
 * the extra remove-timing item.
 *
 * A floating action mode positions itself from [ActionMode.Callback2.onGetContentRect];
 * without that rect the platform draws it at the very top of the screen, so the
 * selection bounds passed to [showMenu] are handed back to the system here.
 */
private class AndroidSelectionToolbar(private val view: View) : TextToolbar {
    var customLabel: () -> String? = { null }
    var customAction: () -> Unit = {}
    private var mode: ActionMode? = null

    override val status: TextToolbarStatus
        get() = if (mode != null) TextToolbarStatus.Shown else TextToolbarStatus.Hidden

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) {
        hide()
        val label = customLabel()
        if (label == null && onCopyRequested == null && onPasteRequested == null &&
            onCutRequested == null && onSelectAllRequested == null
        ) {
            return
        }
        mode = view.startActionMode(
            SelectionCallback(
                anchor = rect,
                label = label,
                onCustom = customAction,
                onCopy = onCopyRequested,
                onCut = onCutRequested,
                onPaste = onPasteRequested,
                onSelectAll = onSelectAllRequested,
                onFinished = { mode = null }
            ),
            ActionMode.TYPE_FLOATING
        )
    }

    override fun hide() {
        mode?.finish()
        mode = null
    }
}

private class SelectionCallback(
    private val anchor: Rect,
    private val label: String?,
    private val onCustom: () -> Unit,
    private val onCopy: (() -> Unit)?,
    private val onCut: (() -> Unit)?,
    private val onPaste: (() -> Unit)?,
    private val onSelectAll: (() -> Unit)?,
    private val onFinished: () -> Unit
) : ActionMode.Callback2() {

    /**
     * Compose reports the selection in window coordinates; [outRect] is expected
     * in the view's own coordinates, so the view's window offset is removed.
     */
    override fun onGetContentRect(mode: ActionMode, view: View, outRect: AndroidRect) {
        if (anchor.isEmpty) {
            // No usable selection bounds: centre the menu instead of the top edge.
            val centreX = view.width / 2
            val centreY = view.height / 2
            outRect.set(centreX, centreY, centreX + 1, centreY + 1)
            return
        }
        val location = IntArray(2)
        view.getLocationInWindow(location)
        outRect.set(
            (anchor.left - location[0]).roundToInt(),
            (anchor.top - location[1]).roundToInt(),
            (anchor.right - location[0]).roundToInt(),
            (anchor.bottom - location[1]).roundToInt()
        )
    }

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        mode.menuInflater.inflate(R.menu.text_selection, menu)
        menu.findItem(R.id.action_remove_timing)?.apply {
            isVisible = label != null
            title = label
        }
        menu.findItem(R.id.action_cut)?.isVisible = onCut != null
        menu.findItem(R.id.action_copy)?.isVisible = onCopy != null
        menu.findItem(R.id.action_paste)?.isVisible = onPaste != null
        menu.findItem(R.id.action_select_all)?.isVisible = onSelectAll != null
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_remove_timing -> onCustom()
            R.id.action_cut -> onCut?.invoke()
            R.id.action_copy -> onCopy?.invoke()
            R.id.action_paste -> onPaste?.invoke()
            R.id.action_select_all -> onSelectAll?.invoke()
            else -> return false
        }
        mode.finish()
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) {
        onFinished()
    }
}
