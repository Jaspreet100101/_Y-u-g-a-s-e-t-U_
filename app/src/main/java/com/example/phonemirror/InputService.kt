package com.example.phonemirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns browser input events into taps, swipes, global actions and text edits.
 * handle() returns "" for gestures, and a result code for text/key input that the browser shows on screen:
 *   ok (via the Phone Mirror keyboard) | ok_a11y (fallback) | paste | no_root | no_field | fail | error
 */
class InputService : AccessibilityService() {

    companion object {
        private const val TAG = "PhoneMirror"
        @Volatile var instance: InputService? = null
    }

    override fun onServiceConnected() { instance = this }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun handle(m: JSONObject): String = try {
        when (m.optString("t")) {
            "gesture" -> { gesture(m.getJSONArray("pts")); "" }
            "scroll" -> { scroll(m.getDouble("x"), m.getDouble("y"), m.getDouble("dy")); "" }
            "nav" -> { nav(m.getString("a")); "" }
            "text" -> typeText(m.getString("s"))
            "key" -> key(m.getString("k"))
            else -> ""
        }
    } catch (e: Exception) {
        Log.w(TAG, "input failed", e)
        "error"
    }

    private fun screen(): Pair<Float, Float> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
    }

    private fun dispatch(path: Path, durationMs: Long) {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun gesture(pts: JSONArray) {
        if (pts.length() == 0) return
        val (sw, sh) = screen()
        val path = Path()
        var lx = -1f
        var ly = -1f
        var lastT = 0L
        for (i in 0 until pts.length()) {
            val p = pts.getJSONArray(i)
            val x = (p.getDouble(0).coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
            val y = (p.getDouble(1).coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
            lastT = p.getLong(2)
            if (i == 0) path.moveTo(x, y) else if (x != lx || y != ly) path.lineTo(x, y)
            lx = x
            ly = y
        }
        dispatch(path, lastT.coerceIn(50L, GestureDescription.getMaxGestureDuration()))
    }

    private fun scroll(nx: Double, ny: Double, dy: Double) {
        val (sw, sh) = screen()
        val x = (nx.coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
        val y0 = (ny.coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
        val dist = sh * 0.25f * (if (dy > 0) 1f else -1f)
        val y1 = (y0 - dist).coerceIn(1f, sh - 1)
        if (y1 == y0) return
        dispatch(Path().apply { moveTo(x, y0); lineTo(x, y1) }, 250L)
    }

    private fun nav(a: String) {
        when (a) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        }
    }

    // ---- text -------------------------------------------------------------------------------

    private fun root(): AccessibilityNodeInfo? =
        rootInActiveWindow ?: windows.firstOrNull { it.isActive || it.isFocused }?.root

    /** The field with input focus; otherwise a focused editable node, otherwise the first editable node on screen. */
    private fun findField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        var firstEditable: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 3000) {
            val n = queue.removeFirst()
            visited++
            if (n.isEditable) {
                if (n.isFocused) return n
                if (firstEditable == null) firstEditable = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
        }
        return firstEditable
    }

    private fun currentText(n: AccessibilityNodeInfo): String =
        if (n.isShowingHintText) "" else n.text?.toString() ?: ""

    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        }
        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, s.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, s.length)
            }
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        }
        return ok
    }

    private fun pasteInto(n: AccessibilityNodeInfo, s: String): Boolean {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("mirror", s))
        return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    // The accessibility route has to read the field, change the text and write it all back. Reading right after a write
    // can return the OLD text (the node snapshot lags), which is what garbled fast typing. So after we write, we trust
    // our own copy of the text for a short while instead of re-reading it.
    private var shadowNode: AccessibilityNodeInfo? = null
    private var shadowText = ""
    private var shadowAt = 0L

    private fun a11yEdit(fallbackPaste: String?, transform: (String) -> String): String {
        val root = root() ?: return "no_root"
        val n = findField(root) ?: return "no_field"
        val now = SystemClock.uptimeMillis()
        val base = if (shadowNode == n && now - shadowAt < 2000) shadowText else currentText(n)
        val next = transform(base)
        if (setText(n, next)) {
            shadowNode = n
            shadowText = next
            shadowAt = now
            return "ok_a11y"
        }
        shadowNode = null
        return if (fallbackPaste != null && pasteInto(n, fallbackPaste)) "paste" else "fail"
    }

    private fun typeText(s: String): String {
        MirrorIME.instance?.let { ime -> if (ime.hasInput() && ime.commit(s)) return "ok" }
        return a11yEdit(s) { it + s }
    }

    private fun key(k: String): String {
        MirrorIME.instance?.let { ime -> if (ime.hasInput() && ime.key(k)) return "ok" }
        return when (k) {
            "Backspace" -> a11yEdit(null) { it.dropLast(1) }
            "Enter" -> {
                val n = root()?.let { findField(it) }
                if (n != null && Build.VERSION.SDK_INT >= 30 &&
                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                ) "ok_a11y" else a11yEdit(null) { it + "\n" }
            }
            else -> ""   // arrows, Home, Tab, Ctrl+A ... need the Phone Mirror keyboard
        }
    }
}








//package com.example.phonemirror
//
//import android.accessibilityservice.AccessibilityService
//import android.accessibilityservice.GestureDescription
//import android.content.ClipData
//import android.content.ClipboardManager
//import android.content.Intent
//import android.graphics.Path
//import android.hardware.display.DisplayManager
//import android.os.Build
//import android.os.Bundle
//import android.util.DisplayMetrics
//import android.util.Log
//import android.view.Display
//import android.view.accessibility.AccessibilityEvent
//import android.view.accessibility.AccessibilityNodeInfo
//import org.json.JSONArray
//import org.json.JSONObject
//
///**
// * Turns browser input events into taps, swipes, global actions and text edits.
// * handle() returns "" for gestures, and a result code for text/key input that the browser shows on screen:
// *   ok | paste | no_root | no_field | fail | error
// */
//class InputService : AccessibilityService() {
//
//    companion object {
//        private const val TAG = "PhoneMirror"
//        @Volatile var instance: InputService? = null
//    }
//
//    override fun onServiceConnected() { instance = this }
//
//    override fun onUnbind(intent: Intent?): Boolean {
//        instance = null
//        return super.onUnbind(intent)
//    }
//
//    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
//    override fun onInterrupt() {}
//
//    fun handle(m: JSONObject): String = try {
//        when (m.optString("t")) {
//            "gesture" -> { gesture(m.getJSONArray("pts")); "" }
//            "scroll" -> { scroll(m.getDouble("x"), m.getDouble("y"), m.getDouble("dy")); "" }
//            "nav" -> { nav(m.getString("a")); "" }
//            "text" -> typeText(m.getString("s"))
//            "key" -> key(m.getString("k"))
//            else -> ""
//        }
//    } catch (e: Exception) {
//        Log.w(TAG, "input failed", e)
//        "error"
//    }
//
//    private fun screen(): Pair<Float, Float> {
//        val dm = DisplayMetrics()
//        @Suppress("DEPRECATION")
//        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
//        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
//    }
//
//    private fun dispatch(path: Path, durationMs: Long) {
//        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
//        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
//    }
//
//    private fun gesture(pts: JSONArray) {
//        if (pts.length() == 0) return
//        val (sw, sh) = screen()
//        val path = Path()
//        var lx = -1f
//        var ly = -1f
//        var lastT = 0L
//        for (i in 0 until pts.length()) {
//            val p = pts.getJSONArray(i)
//            val x = (p.getDouble(0).coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
//            val y = (p.getDouble(1).coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
//            lastT = p.getLong(2)
//            if (i == 0) path.moveTo(x, y) else if (x != lx || y != ly) path.lineTo(x, y)
//            lx = x
//            ly = y
//        }
//        dispatch(path, lastT.coerceIn(50L, GestureDescription.getMaxGestureDuration()))
//    }
//
//    private fun scroll(nx: Double, ny: Double, dy: Double) {
//        val (sw, sh) = screen()
//        val x = (nx.coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
//        val y0 = (ny.coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
//        val dist = sh * 0.25f * (if (dy > 0) 1f else -1f)
//        val y1 = (y0 - dist).coerceIn(1f, sh - 1)
//        if (y1 == y0) return
//        dispatch(Path().apply { moveTo(x, y0); lineTo(x, y1) }, 250L)
//    }
//
//    private fun nav(a: String) {
//        when (a) {
//            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
//            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
//            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
//            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
//        }
//    }
//
//    // ---- text -------------------------------------------------------------------------------
//
//    private fun root(): AccessibilityNodeInfo? =
//        rootInActiveWindow ?: windows.firstOrNull { it.isActive || it.isFocused }?.root
//
//    /** The field with input focus; otherwise a focused editable node, otherwise the first editable node on screen. */
//    private fun findField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
//        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
//        var firstEditable: AccessibilityNodeInfo? = null
//        val queue = ArrayDeque<AccessibilityNodeInfo>()
//        queue.addLast(root)
//        var visited = 0
//        while (queue.isNotEmpty() && visited < 3000) {
//            val n = queue.removeFirst()
//            visited++
//            if (n.isEditable) {
//                if (n.isFocused) return n
//                if (firstEditable == null) firstEditable = n
//            }
//            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
//        }
//        return firstEditable
//    }
//
//    private fun currentText(n: AccessibilityNodeInfo): String =
//        if (n.isShowingHintText) "" else n.text?.toString() ?: ""
//
//    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
//        val args = Bundle().apply {
//            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
//        }
//        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
//        if (ok) {
//            val sel = Bundle().apply {
//                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, s.length)
//                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, s.length)
//            }
//            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
//        }
//        return ok
//    }
//
//    private fun pasteInto(n: AccessibilityNodeInfo, s: String): Boolean {
//        val cm = getSystemService(ClipboardManager::class.java)
//        cm.setPrimaryClip(ClipData.newPlainText("mirror", s))
//        return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
//    }
//
//    private fun typeText(s: String): String {
//        val root = root() ?: return "no_root"
//        val n = findField(root) ?: return "no_field"
//        if (setText(n, currentText(n) + s)) return "ok"
//        return if (pasteInto(n, s)) "paste" else "fail"
//    }
//
//    private fun key(k: String): String {
//        val root = root() ?: return "no_root"
//        val n = findField(root) ?: return "no_field"
//        return when (k) {
//            "Backspace" -> {
//                val t = currentText(n)
//                if (t.isEmpty() || setText(n, t.dropLast(1))) "ok" else "fail"
//            }
//            "Enter" -> {
//                val done = Build.VERSION.SDK_INT >= 30 &&
//                        n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
//                if (done || setText(n, currentText(n) + "\n")) "ok" else "fail"
//            }
//            else -> ""
//        }
//    }
//}
//
//
//
//
////package com.example.phonemirror
////
////import android.accessibilityservice.AccessibilityService
////import android.accessibilityservice.GestureDescription
////import android.content.ClipData
////import android.content.ClipboardManager
////import android.content.Intent
////import android.graphics.Path
////import android.hardware.display.DisplayManager
////import android.os.Build
////import android.os.Bundle
////import android.util.DisplayMetrics
////import android.view.Display
////import android.view.accessibility.AccessibilityEvent
////import android.view.accessibility.AccessibilityNodeInfo
////import org.json.JSONArray
////import org.json.JSONObject
////
/////**
//// * Turns browser input events into taps, swipes, global actions and text edits.
//// * Coordinates arrive normalised to 0..1.
//// *
//// *   {"t":"gesture","pts":[[x,y,ms],...]}   {"t":"scroll","x":..,"y":..,"dy":..}
//// *   {"t":"nav","a":"back|home|recents|notifications"}
//// *   {"t":"text","s":"abc"}   {"t":"key","k":"Backspace|Enter"}
//// */
////class InputService : AccessibilityService() {
////
////    companion object {
////        @Volatile var instance: InputService? = null
////    }
////
////    override fun onServiceConnected() { instance = this }
////
////    override fun onUnbind(intent: Intent?): Boolean {
////        instance = null
////        return super.onUnbind(intent)
////    }
////
////    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
////    override fun onInterrupt() {}
////
////    fun handle(m: JSONObject) {
////        try {
////            when (m.optString("t")) {
////                "gesture" -> gesture(m.getJSONArray("pts"))
////                "scroll" -> scroll(m.getDouble("x"), m.getDouble("y"), m.getDouble("dy"))
////                "nav" -> nav(m.getString("a"))
////                "text" -> typeText(m.getString("s"))
////                "key" -> key(m.getString("k"))
////            }
////        } catch (_: Exception) {
////        }
////    }
////
////    private fun screen(): Pair<Float, Float> {
////        val dm = DisplayMetrics()
////        @Suppress("DEPRECATION")
////        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
////        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
////    }
////
////    private fun dispatch(path: Path, durationMs: Long) {
////        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
////        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
////    }
////
////    private fun gesture(pts: JSONArray) {
////        if (pts.length() == 0) return
////        val (sw, sh) = screen()
////        val path = Path()
////        var lx = -1f
////        var ly = -1f
////        var lastT = 0L
////        for (i in 0 until pts.length()) {
////            val p = pts.getJSONArray(i)
////            val x = (p.getDouble(0).coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
////            val y = (p.getDouble(1).coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
////            lastT = p.getLong(2)
////            if (i == 0) path.moveTo(x, y) else if (x != lx || y != ly) path.lineTo(x, y)
////            lx = x
////            ly = y
////        }
////        dispatch(path, lastT.coerceIn(50L, GestureDescription.getMaxGestureDuration()))
////    }
////
////    private fun scroll(nx: Double, ny: Double, dy: Double) {
////        val (sw, sh) = screen()
////        val x = (nx.coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
////        val y0 = (ny.coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
////        val dist = sh * 0.25f * (if (dy > 0) 1f else -1f)
////        val y1 = (y0 - dist).coerceIn(1f, sh - 1)
////        if (y1 == y0) return
////        dispatch(Path().apply { moveTo(x, y0); lineTo(x, y1) }, 250L)
////    }
////
////    private fun nav(a: String) {
////        when (a) {
////            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
////            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
////            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
////            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
////        }
////    }
////
////    // ---- text -------------------------------------------------------------------------------
////
////    /** The text field that has input focus. Falls back to walking the window for a focused / any editable node. */
////    private fun focused(): AccessibilityNodeInfo? {
////        val root = rootInActiveWindow
////            ?: windows.firstOrNull { it.isActive || it.isFocused }?.root
////            ?: return null
////        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
////
////        var firstEditable: AccessibilityNodeInfo? = null
////        val queue = ArrayDeque<AccessibilityNodeInfo>()
////        queue.addLast(root)
////        var visited = 0
////        while (queue.isNotEmpty() && visited < 3000) {
////            val n = queue.removeFirst()
////            visited++
////            if (n.isEditable) {
////                if (n.isFocused) return n
////                if (firstEditable == null) firstEditable = n
////            }
////            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.addLast(it) }
////        }
////        return firstEditable
////    }
////
////    private fun currentText(n: AccessibilityNodeInfo): String =
////        if (n.isShowingHintText) "" else n.text?.toString() ?: ""
////
////    private fun setText(n: AccessibilityNodeInfo, s: String): Boolean {
////        val args = Bundle().apply {
////            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
////        }
////        val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
////        if (ok) {
////            val sel = Bundle().apply {
////                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, s.length)
////                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, s.length)
////            }
////            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
////        }
////        return ok
////    }
////
////    /** Second route for fields that ignore SET_TEXT (some WebViews / custom editors): put it on the clipboard and paste. */
////    private fun pasteInto(n: AccessibilityNodeInfo, s: String) {
////        val cm = getSystemService(ClipboardManager::class.java)
////        cm.setPrimaryClip(ClipData.newPlainText("mirror", s))
////        n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
////    }
////
////    private fun typeText(s: String) {
////        val n = focused() ?: return
////        if (!setText(n, currentText(n) + s)) pasteInto(n, s)
////    }
////
////    private fun key(k: String) {
////        val n = focused() ?: return
////        when (k) {
////            "Backspace" -> {
////                val t = currentText(n)
////                if (t.isNotEmpty()) setText(n, t.dropLast(1))
////            }
////            "Enter" -> {
////                val done = Build.VERSION.SDK_INT >= 30 &&
////                        n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
////                if (!done) setText(n, currentText(n) + "\n")
////            }
////        }
////    }
////}
////
////
////
//////package com.example.phonemirror
//////
//////import android.accessibilityservice.AccessibilityService
//////import android.accessibilityservice.GestureDescription
//////import android.content.Intent
//////import android.graphics.Path
//////import android.hardware.display.DisplayManager
//////import android.os.Build
//////import android.os.Bundle
//////import android.util.DisplayMetrics
//////import android.view.Display
//////import android.view.accessibility.AccessibilityEvent
//////import android.view.accessibility.AccessibilityNodeInfo
//////import org.json.JSONArray
//////import org.json.JSONObject
//////
///////**
////// * Turns browser input events into taps, swipes, global actions and text edits.
////// * All coordinates arrive normalised to 0..1 so the browser never needs to know the phone's resolution.
////// *
////// * Messages:
////// *   {"t":"gesture","pts":[[x,y,ms],...]}   one finger stroke (tap = 1-2 points, drag/swipe = many)
////// *   {"t":"scroll","x":..,"y":..,"dy":..}   mouse wheel -> short swipe
////// *   {"t":"nav","a":"back|home|recents|notifications"}
////// *   {"t":"text","s":"abc"}                 append text to the focused field
////// *   {"t":"key","k":"Backspace|Enter"}
////// */
//////class InputService : AccessibilityService() {
//////
//////    companion object {
//////        @Volatile var instance: InputService? = null
//////    }
//////
//////    override fun onServiceConnected() { instance = this }
//////
//////    override fun onUnbind(intent: Intent?): Boolean {
//////        instance = null
//////        return super.onUnbind(intent)
//////    }
//////
//////    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
//////    override fun onInterrupt() {}
//////
//////    fun handle(m: JSONObject) {
//////        try {
//////            when (m.optString("t")) {
//////                "gesture" -> gesture(m.getJSONArray("pts"))
//////                "scroll" -> scroll(m.getDouble("x"), m.getDouble("y"), m.getDouble("dy"))
//////                "nav" -> nav(m.getString("a"))
//////                "text" -> typeText(m.getString("s"))
//////                "key" -> key(m.getString("k"))
//////            }
//////        } catch (_: Exception) {
//////            // Malformed message from the network: ignore.
//////        }
//////    }
//////
//////    private fun screen(): Pair<Float, Float> {
//////        val dm = DisplayMetrics()
//////        @Suppress("DEPRECATION")
//////        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
//////        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
//////    }
//////
//////    private fun dispatch(path: Path, durationMs: Long) {
//////        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
//////        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
//////    }
//////
//////    private fun gesture(pts: JSONArray) {
//////        if (pts.length() == 0) return
//////        val (sw, sh) = screen()
//////        val path = Path()
//////        var lx = -1f
//////        var ly = -1f
//////        var lastT = 0L
//////        for (i in 0 until pts.length()) {
//////            val p = pts.getJSONArray(i)
//////            val x = (p.getDouble(0).coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
//////            val y = (p.getDouble(1).coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
//////            lastT = p.getLong(2)
//////            if (i == 0) {
//////                path.moveTo(x, y)
//////            } else if (x != lx || y != ly) { // skip zero-length segments: a bare moveTo is a tap
//////                path.lineTo(x, y)
//////            }
//////            lx = x
//////            ly = y
//////        }
//////        dispatch(path, lastT.coerceIn(50L, GestureDescription.getMaxGestureDuration()))
//////    }
//////
//////    private fun scroll(nx: Double, ny: Double, dy: Double) {
//////        val (sw, sh) = screen()
//////        val x = (nx.coerceIn(0.0, 1.0) * (sw - 1)).toFloat()
//////        val y0 = (ny.coerceIn(0.0, 1.0) * (sh - 1)).toFloat()
//////        // Wheel down (dy > 0) = finger moves up.
//////        val dist = sh * 0.25f * (if (dy > 0) 1f else -1f)
//////        val y1 = (y0 - dist).coerceIn(1f, sh - 1)
//////        if (y1 == y0) return
//////        val path = Path().apply { moveTo(x, y0); lineTo(x, y1) }
//////        dispatch(path, 250L)
//////    }
//////
//////    private fun nav(a: String) {
//////        when (a) {
//////            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
//////            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
//////            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
//////            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
//////        }
//////    }
//////
//////    // ---- text -------------------------------------------------------------------------------
//////
//////    private fun focused(): AccessibilityNodeInfo? =
//////        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
//////
//////    private fun currentText(n: AccessibilityNodeInfo): String =
//////        if (n.isShowingHintText) "" else n.text?.toString() ?: ""
//////
//////    private fun setText(n: AccessibilityNodeInfo, s: String) {
//////        val args = Bundle().apply {
//////            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
//////        }
//////        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
//////        val sel = Bundle().apply {
//////            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, s.length)
//////            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, s.length)
//////        }
//////        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
//////    }
//////
//////    private fun typeText(s: String) {
//////        val n = focused() ?: return
//////        setText(n, currentText(n) + s)
//////    }
//////
//////    private fun key(k: String) {
//////        val n = focused() ?: return
//////        when (k) {
//////            "Backspace" -> {
//////                val t = currentText(n)
//////                if (t.isNotEmpty()) setText(n, t.dropLast(1))
//////            }
//////            "Enter" -> {
//////                if (Build.VERSION.SDK_INT >= 30) {
//////                    n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
//////                } else {
//////                    setText(n, currentText(n) + "\n")
//////                }
//////            }
//////        }
//////    }
//////}
