package dev.eclipse.ssh.ui.terminal

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The width the PC-width view draws a session at, in columns.
 *
 * 132 is not a rounded-up phone number: it is the width a VT-series terminal - and every
 * desktop terminal after them - put on the screen, and it is still the width full-screen
 * programs assume a wide window means. A TUI laid out for it (opencode's plan picker with
 * its two-pane layout, `df -h` on a busy host, a mail reader with sidebars) folds or clips
 * at a phone's native forty-odd columns; forced to 132 with the font shrunk to fit, the
 * whole line is on the screen at once, which is the entire point of the view.
 */
const val PC_WIDTH_COLUMNS = 132

/**
 * The widest of the app-wide floor and the host's own width: a viewport report resizes the
 * pty, and the first one arrives before any output does, so the floor is what a phone
 * portrait screen gets until the settings say wider.
 */
internal fun minTerminalColumns(
    settingColumns: Int,
    hostColumns: Int,
): Int = maxOf(settingColumns.coerceAtLeast(0), hostColumns.coerceAtLeast(0))

/**
 * The gap between the grid and the screen edge, derived from the screen rather than from the
 * terminal's own box: the box loses height to the software keyboard, and a margin derived
 * from it would shrink every time the keyboard opened.
 */
fun terminalTextInset(
    screenWidthDp: Int,
    screenHeightDp: Int,
): Dp =
    when {
        screenWidthDp >= 1200 -> 48.dp
        screenWidthDp >= 840 -> 32.dp
        screenWidthDp >= 600 -> 24.dp
        else -> 12.dp
    }
