package org.mozkey.inputmethod.engine

import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.KeyEvent as MozcKeyEvent

/** Physical-keyboard shortcut that toggles between kana and direct (ALPHABET) input. */
enum class SwitchShortcut { SHIFT_SPACE, CTRL_SPACE, ALT_SPACE }

/** Alt modifier state of the physical keyboard. */
enum class AltState {
    /** No Alt pending; keys reach the editor unmodified. */
    OFF,

    /** Alt is down, so a key pressed now is an Alt chord. */
    PRESSED,

    /** Alt is down and was already used: it keeps applying until it comes up. */
    HOLD_USED,

    /** Alt was tapped; the next keystroke only is an Alt chord. */
    ONE_SHOT,

    /** Alt was tapped again to cancel; stay quiet until the key comes up. */
    CANCELLED_WAIT_UP,
}

/**
 * One-shot Alt for physical keyboards (e.g. Unihertz Titan 2 Elite): tapping Alt
 * arms exactly the next keystroke, holding it keeps Alt applied while it stays
 * down, and tapping it again cancels before anything is typed.
 */
class HardwareModifierState {
    var alt: AltState = AltState.OFF
        private set

    /** True while Alt should modify the next (or the current) keystroke. */
    val altApplied: Boolean
        get() = alt == AltState.PRESSED || alt == AltState.HOLD_USED || alt == AltState.ONE_SHOT

    /** Forgets any pending Alt, e.g. when the field or the configuration changes. */
    fun reset() {
        alt = AltState.OFF
    }

    fun onAltDown() {
        alt = when (alt) {
            AltState.OFF -> AltState.PRESSED
            AltState.ONE_SHOT -> AltState.CANCELLED_WAIT_UP
            else -> alt
        }
    }

    fun onAltUp() {
        alt = when (alt) {
            // A tap (no chord in between) leaves the one-shot armed for one key.
            AltState.PRESSED -> AltState.ONE_SHOT
            else -> AltState.OFF
        }
    }

    /**
     * Another key was used. A held Alt keeps applying; a one-shot is spent by the
     * keystroke it modified. Bare modifiers must call this only after the key they
     * modify, so Shift before a chord never cancels the one-shot.
     */
    fun markAltUsed() {
        alt = when (alt) {
            AltState.PRESSED -> AltState.HOLD_USED
            AltState.ONE_SHOT -> AltState.OFF
            else -> alt
        }
    }
}

/** What the IME service should do with one physical key event. */
sealed interface HardwareKeyResult {
    /** Switch between kana and direct input. */
    object ToggleMode : HardwareKeyResult

    /** Forward [key] to the Mozc session; character keys start/extend a composition. */
    data class SendMozcKey(val key: MozcKeyEvent, val isCharacter: Boolean) : HardwareKeyResult

    /** Commit [text] straight into the editor; direct input and password fields. */
    data class CommitDirect(val text: String) : HardwareKeyResult

    /** Swallow the event without doing anything else (modifier keys). */
    object ConsumeOnly : HardwareKeyResult

    /** Do not consume the event; let the target app handle it. */
    object PassThrough : HardwareKeyResult
}

/**
 * Routes physical keyboard events (e.g. Unihertz Titan 2 Elite) without touching
 * the editor. Keeping this pure makes it testable from the service and unit tests.
 *
 * The keyboard has a single Alt key but the IME also consumes it, so the editor
 * never sees the modifier itself. [HardwareModifierState] carries what the editor
 * would otherwise have derived from the physical key, and Alt chords are turned
 * into plain characters here.
 */
object HardwareKeyHandler {

    fun isAltKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT

    /**
     * Drives [state] from an Alt key-down and reports whether it was an Alt key.
     * Auto-repeat changes nothing: the state only moves on the first press.
     */
    fun onAltKeyDown(state: HardwareModifierState, event: KeyEvent): Boolean {
        if (!isAltKey(event.keyCode)) return false
        if (event.repeatCount == 0) state.onAltDown()
        return true
    }

    /**
     * Drives [state] from an Alt key-up and reports whether it was an Alt key.
     * The caller consumes this event, so the tap never reaches the editor.
     */
    fun onAltKeyUp(state: HardwareModifierState, event: KeyEvent): Boolean {
        if (!isAltKey(event.keyCode)) return false
        state.onAltUp()
        return true
    }

    fun isToggleShortcut(
        event: KeyEvent,
        shortcut: SwitchShortcut,
        altActive: Boolean = event.isAltPressed,
        symSwitchesMode: Boolean = true,
    ): Boolean =
        when (event.keyCode) {
            KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            KeyEvent.KEYCODE_EISU,
            KeyEvent.KEYCODE_KANA,
            KeyEvent.KEYCODE_LANGUAGE_SWITCH -> true
            KeyEvent.KEYCODE_SYM ->
                symSwitchesMode && !event.isCtrlPressed && !event.isMetaPressed
            KeyEvent.KEYCODE_SPACE -> when (shortcut) {
                SwitchShortcut.SHIFT_SPACE -> event.isShiftPressed
                SwitchShortcut.CTRL_SPACE -> event.isCtrlPressed
                // One-shot Alt counts, so Alt Space still switches the input mode.
                SwitchShortcut.ALT_SPACE -> altActive
            }
            else -> false
        }

    fun handle(
        state: HardwareModifierState,
        event: KeyEvent,
        composing: Boolean,
        isKanaMode: Boolean,
        fieldIsPassword: Boolean,
        shortcut: SwitchShortcut,
        symSwitchesMode: Boolean = true,
    ): HardwareKeyResult {
        // The service handles the Alt key itself; keep this defensive branch so a
        // stray event can never be mistaken for a chord.
        if (isAltKey(event.keyCode)) {
            if (event.repeatCount == 0) state.onAltDown()
            return HardwareKeyResult.ConsumeOnly
        }

        // A one-shot Alt is not visible in the event, so fold it into the meta
        // state that key mapping and shortcut matching see (leave a physical Alt
        // untouched so right-Alt / AltGr bits stay intact).
        val altActive = state.altApplied || event.isAltPressed
        val metaState =
            if (altActive && !event.isAltPressed) event.metaState or ALT_META_MASK else event.metaState

        fun done(result: HardwareKeyResult): HardwareKeyResult {
            // Every ordinary key uses up a pending one-shot. A bare modifier is
            // only preparation for the next key, so it leaves the one-shot armed;
            // a Sym toggle acts instead, so it spends the one-shot like Space.
            if (event.keyCode !in MODIFIER_KEY_CODES || result == HardwareKeyResult.ToggleMode) {
                state.markAltUsed()
            }
            return result
        }

        // A password field is typed through by the app, so only Alt chords are
        // taken from it here; the switch shortcuts must not fire there.
        if (!fieldIsPassword && isToggleShortcut(event, shortcut, altActive, symSwitchesMode)) {
            return done(HardwareKeyResult.ToggleMode)
        }
        // Ctrl/Meta chords belong to the app (shortcuts, copy/paste, ...).
        if (event.isCtrlPressed || event.isMetaPressed) {
            return done(HardwareKeyResult.PassThrough)
        }

        val ch = event.getUnicodeChar(metaState)
        val printable = ch > 0 &&
            (ch and KeyCharacterMap.COMBINING_ACCENT) == 0 &&
            !Character.isISOControl(ch)

        if (altActive && printable && event.keyCode !in SPECIAL_KEY_CODES) {
            // Password fields must never reach the engine, and direct input does
            // not use it, so both commit the mapped character themselves.
            return done(
                if (isKanaMode && !fieldIsPassword) {
                    HardwareKeyResult.SendMozcKey(MozcMessages.charKey(ch), isCharacter = true)
                } else {
                    HardwareKeyResult.CommitDirect(String(Character.toChars(ch)))
                }
            )
        }

        if (!isKanaMode || fieldIsPassword) return done(HardwareKeyResult.PassThrough)

        if (composing) {
            composingSpecialKey(event)?.let {
                return done(HardwareKeyResult.SendMozcKey(it, isCharacter = false))
            }
        } else if (event.keyCode in SPECIAL_KEY_CODES) {
            // With nothing composing, these keys edit/navigate in the app instead.
            return done(HardwareKeyResult.PassThrough)
        }

        if (!printable) return done(HardwareKeyResult.PassThrough)
        return done(HardwareKeyResult.SendMozcKey(MozcMessages.charKey(ch), isCharacter = true))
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

    /** META_ALT_ON plus the left bit, which is what a chord on the Alt key reports. */
    private val ALT_META_MASK = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON

    /** Keys that only prepare the next one, so they never spend a one-shot. */
    private val MODIFIER_KEY_CODES = setOf(
        KeyEvent.KEYCODE_SHIFT_LEFT,
        KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_CTRL_LEFT,
        KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_META_LEFT,
        KeyEvent.KEYCODE_META_RIGHT,
        KeyEvent.KEYCODE_CAPS_LOCK,
        KeyEvent.KEYCODE_NUM_LOCK,
        KeyEvent.KEYCODE_SCROLL_LOCK,
        KeyEvent.KEYCODE_FUNCTION,
        KeyEvent.KEYCODE_SYM,
    )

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
