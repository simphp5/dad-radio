package com.fmbox.radio

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Reads a USB or Bluetooth number keypad, even when the screen is off or another app is open.
 * (Android only allows this through an accessibility service: turn it on once in
 *  Settings > Accessibility > Dad's radio keypad.)
 *
 * Keypad layout (stick bumps on 7 and 9):
 *     7 YouTube     8 -          9 TV
 *     4 FM prev     5 what+time  6 FM next
 *     1 vol -       2 -          3 vol +
 *     0 power
 * Hold 7 or 9 and speak (into the phone's mic) to search.
 */
class KeypadService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var holdKey: String? = null
    private var holding = false
    private val holdRun = Runnable { holding = true; RadioService.box?.talkPressedPhone(if (holdKey == "youtube") "yt" else "tv") }

    private var longKey: String? = null
    private var longFired = false
    private val longRun = Runnable { longFired = true; RadioService.box?.handle(if (longKey == "next") "save" else "saved") }

    private fun action(code: Int): String? = when (code) {
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "prev"
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> "youtube"
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> "tv"
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1, KeyEvent.KEYCODE_NUMPAD_SUBTRACT, KeyEvent.KEYCODE_MINUS -> "vol_down"
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3, KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_PLUS -> "vol_up"
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "power"
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> "what_time"
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2, KeyEvent.KEYCODE_CALL, KeyEvent.KEYCODE_HEADSETHOOK -> "call"
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> "messages"
        KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_NUMPAD_DOT -> "today"
        KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> "save"
        KeyEvent.KEYCODE_POUND, KeyEvent.KEYCODE_NUMPAD_ENTER -> "saved"
        else -> null
    }

    override fun onKeyEvent(e: KeyEvent): Boolean {
        val box = RadioService.box ?: return false
        val a = action(e.keyCode) ?: return false       // other keys (like the phone's volume keys) work as normal
        val down = e.action == KeyEvent.ACTION_DOWN
        when (a) {
            "youtube", "tv" -> {
                if (down && e.repeatCount == 0) { holdKey = a; holding = false; main.postDelayed(holdRun, 400) }
                else if (!down && holdKey == a) {
                    main.removeCallbacks(holdRun)
                    if (holding) box.talkReleasedPhone(if (a == "youtube") "yt" else "tv") else box.handle(a + "_tap")
                    holdKey = null; holding = false
                }
            }
            // Prev/Next: tap = previous/next; hold 1.5 s = Next saves the YouTube video, Prev plays the saved ones
            "prev", "next" -> {
                if (down && e.repeatCount == 0) {
                    longKey = a; longFired = false
                    main.postDelayed(longRun, 1500)
                } else if (!down && longKey == a) {
                    main.removeCallbacks(longRun)
                    if (!longFired) box.handle(a)
                    longKey = null
                }
            }
            "vol_up", "vol_down" -> if (down && (e.repeatCount == 0 || e.repeatCount % 3 == 0)) box.handle(a)
                        else -> if (down && e.repeatCount == 0) box.handle(a)
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
