package com.lrcstudio.app.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

@Composable
actual fun rememberSelectionToolbar(
    customLabel: String?,
    onCustomAction: () -> Unit
): TextToolbar {
    val controller = remember { SelectionMenuController() }
    controller.label = customLabel
    controller.action = onCustomAction
    if (controller.visible) {
        SelectionMenu(controller)
    }
    return controller.toolbar
}

/** State behind the desktop selection menu. */
private class SelectionMenuController {
    var rect by mutableStateOf(Rect.Zero)
    var visible by mutableStateOf(false)
    var label: String? = null
    var action: () -> Unit = {}
    var copy by mutableStateOf<(() -> Unit)?>(null)
    var cut by mutableStateOf<(() -> Unit)?>(null)
    var paste by mutableStateOf<(() -> Unit)?>(null)
    var selectAll by mutableStateOf<(() -> Unit)?>(null)

    val toolbar: TextToolbar = object : TextToolbar {
        override val status: TextToolbarStatus
            get() = if (visible) TextToolbarStatus.Shown else TextToolbarStatus.Hidden

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?
        ) {
            this@SelectionMenuController.rect = rect
            copy = onCopyRequested
            cut = onCutRequested
            paste = onPasteRequested
            selectAll = onSelectAllRequested
            visible = true
        }

        override fun hide() {
            visible = false
        }
    }
}

/** The selection menu itself: the usual actions plus dropping the markers. */
@Composable
private fun SelectionMenu(controller: SelectionMenuController) {
    Popup(
        popupPositionProvider = remember(controller.rect) {
            SelectionMenuPositionProvider(controller.rect)
        },
        onDismissRequest = { controller.visible = false },
        properties = PopupProperties(focusable = false)
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start
            ) {
                controller.label?.let { label ->
                    MenuAction(label) {
                        controller.action()
                        controller.visible = false
                    }
                }
                controller.cut?.let { cut ->
                    MenuAction("Cut") { cut(); controller.visible = false }
                }
                controller.copy?.let { copy ->
                    MenuAction("Copy") { copy(); controller.visible = false }
                }
                controller.paste?.let { paste ->
                    MenuAction("Paste") { paste(); controller.visible = false }
                }
                controller.selectAll?.let { selectAll ->
                    MenuAction("Select all") { selectAll(); controller.visible = false }
                }
            }
        }
    }
}

@Composable
private fun MenuAction(label: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(text = label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/** Places the menu right above the selection, like a platform toolbar does. */
private class SelectionMenuPositionProvider(private val anchor: Rect) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val gap = 8
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val x = (anchor.center.x.toInt() - popupContentSize.width / 2).coerceIn(0, maxX)
        val above = anchor.top.toInt() - popupContentSize.height - gap
        val y = if (above >= 0) above else anchor.bottom.toInt() + gap
        return IntOffset(x, y)
    }
}
