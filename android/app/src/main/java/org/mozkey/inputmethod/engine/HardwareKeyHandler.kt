package org.mozkey.inputmethod.engine

import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.KeyEvent as MozcKeyEvent

/** Physical-keyboard shortcut that toggles between kana and direct (ALPHABET) input. */
enum class SwitchShortcut { SHIFT_SPACE, CTRL_SPACE, ALT_SPACE }

/** What the IME service should do with one physical key event. */
sealed interface HardwareKeyResult {
    /** Switch between kana and direct input. */
    object ToggleMode : HardwareKeyResult

    /** Forward [key] to the Mozc session; character keys start/extend a composition. */
    data class SendMozcKey(val key: MozcKeyEvent, val isCharacter: Boolean) : HardwareKeyResult

    /** Do not consume the event; let the target app handle it. */
    object PassThrough : HardwareKeyResult
}

/**
 * Routes physical keyboard events (e.g. Unihertz Titan 2 Elite) without touching
 * the editor. Keeping this pure makes it testable from the service and unit tests.
 */
object HardwareKeyHandler {

    fun isToggleShortcut(event: KeyEvent, shortcut: SwitchShortcut): Boolean =
        when (event.keyCode) {
            KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            KeyEvent.KEYCODE_EISU,
            KeyEvent.KEYCODE_KANA,
            KeyEvent.KEYCODE_LANGUAGE_SWITCH -> true
            KeyEvent.KEYCODE_SPACE -> when (shortcut) {
                SwitchShortcut.SHIFT_SPACE -> event.isShiftPressed
                SwitchShortcut.CTRL_SPACE -> event.isCtrlPressed
                SwitchShortcut.ALT_SPACE -> event.isAltPressed
            }
            else -> false
        }

    fun handle(
        event: KeyEvent,
        composing: Boolean,
        isKanaMode: Boolean,
        shortcut: SwitchShortcut,
    ): HardwareKeyResult {
        if (isToggleShortcut(event, shortcut)) return HardwareKeyResult.ToggleMode
        if (!isKanaMode) return HardwareKeyResult.PassThrough
        // Ctrl/Meta chords belong to the app (shortcuts, copy/paste, ...), unless
        // they were the mode-switch shortcut handled above.
        if (event.isCtrlPressed || event.isMetaPressed) return HardwareKeyResult.PassThrough

        if (composing) {
            composingSpecialKey(event)?.let {
                return HardwareKeyResult.SendMozcKey(it, isCharacter = false)
            }
        } else if (event.keyCode in SPECIAL_KEY_CODES) {
            // With nothing composing, these keys edit/navigate in the app instead.
            return HardwareKeyResult.PassThrough
        }

        val ch = event.getUnicodeChar(event.metaState)
        if (ch <= 0 ||
            (ch and KeyCharacterMap.COMBINING_ACCENT) != 0 ||
            Character.isISOControl(ch)
        ) {
            return HardwareKeyResult.PassThrough
        }
        return HardwareKeyResult.SendMozcKey(MozcMessages.charKey(ch), isCharacter = true)
    }

    private fun composingSpecialKey(event: KeyEvent): MozcKeyEvent? = when (event.keyCode) {
        KeyEvent.KEYCODE_SPACE ->
            // Shift+Space reaches here only when it is not the switch shortcut.
            if (event.isShiftPressed) {
                MozcMessages.specialKeyWithModifiers(
                    MozcKeyEvent.SpecialKey.SPACE,
                    MozcKeyEvent.ModifierKey.SHIFT,
                )
            } else {
                MozcMessages.specialKey(MozcKeyEvent.SpecialKey.SPACE)
            }
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.VIRTUAL_ENTER)
        KeyEvent.KEYCODE_DEL -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.BACKSPACE)
        KeyEvent.KEYCODE_DPAD_LEFT -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.VIRTUAL_LEFT)
        KeyEvent.KEYCODE_DPAD_RIGHT -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.VIRTUAL_RIGHT)
        KeyEvent.KEYCODE_DPAD_UP -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.UP)
        KeyEvent.KEYCODE_DPAD_DOWN -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.DOWN)
        KeyEvent.KEYCODE_ESCAPE -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.ESCAPE)
        KeyEvent.KEYCODE_TAB -> MozcMessages.specialKey(MozcKeyEvent.SpecialKey.TAB)
        else -> null
    }

    private val SPECIAL_KEY_CODES = setOf(
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_ESCAPE,
        KeyEvent.KEYCODE_TAB,
    )
}
