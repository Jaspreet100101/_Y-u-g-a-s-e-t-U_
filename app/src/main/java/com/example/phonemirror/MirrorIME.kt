package com.example.phonemirror

import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A minimal keyboard whose only job is to receive text and key presses from the browser and hand them to
 * the focused app the same way a real keyboard does (commitText / key events). This is exact: no guessing the
 * field's current text, so nothing gets garbled, backspace always works, and arrow keys are supported.
 */
class MirrorIME : InputMethodService() {

    companion object {
        @Volatile var instance: MirrorIME? = null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onEvaluateInputViewShown(): Boolean = true

    override fun onCreateInputView(): View {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF202124.toInt())
        }
        row.addView(TextView(this).apply {
            text = "Phone Mirror keyboard\nType on your computer"
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Button(this).apply {
            text = "Switch keyboard"
            isAllCaps = false
            setOnClickListener { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        })
        return row
    }

    /** True while a text field is focused and bound to this keyboard. */
    fun hasInput(): Boolean {
        val info = currentInputEditorInfo ?: return false
        return currentInputConnection != null && info.inputType != InputType.TYPE_NULL
    }

    fun commit(s: String): Boolean = currentInputConnection?.commitText(s, 1) ?: false

    /** Returns false if the key isn't handled here. */
    fun key(k: String): Boolean {
        val ic = currentInputConnection ?: return false
        when (k) {
            "Backspace" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            "Delete" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_FORWARD_DEL)
            "ArrowLeft" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
            "ArrowRight" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
            "ArrowUp" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_UP)
            "ArrowDown" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_DOWN)
            "Home" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_HOME)
            "End" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_MOVE_END)
            "Tab" -> sendDownUpKeyEvents(KeyEvent.KEYCODE_TAB)
            "Enter" -> enter()
            "ctrl+a" -> ic.performContextMenuAction(android.R.id.selectAll)
            "ctrl+c" -> ic.performContextMenuAction(android.R.id.copy)
            "ctrl+x" -> ic.performContextMenuAction(android.R.id.cut)
            else -> return false
        }
        return true
    }

    /** Search/Go/Send fields get their action; multi-line fields get a newline. */
    private fun enter() {
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val multiline = ((info?.inputType ?: 0) and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        val noAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!multiline && !noAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }
}