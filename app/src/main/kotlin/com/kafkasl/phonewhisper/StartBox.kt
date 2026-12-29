package com.kafkasl.phonewhisper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import kotlin.concurrent.thread

/**
 * The text box a dictation started in, so its words go there and never into another chat opened before
 * they came back (Isaac, 2026-12-29). Main thread only.
 *
 * On Android 13 and later the keyboard connection answers most of the time: while no box was started or
 * left since the dictation began ([inputs]), the cursor is still in the same one, with nothing to look up.
 * Otherwise the box itself is looked up again.
 *
 * Turning the phone makes most apps build their screen anew, so the box is a new one ([SameBox]). It is
 * looked for as soon as the old one is gone ([look], on every window or focus event), and the first screen
 * seen then decides: waiting until the words arrive would take another chat opened after the turn for it.
 * Only a window that went from upright to sideways or back is believed to be the turned one. Any other change
 * (dark mode, font size) looks the same as opening another chat, so if the box is gone after one, the words are copied.
 */
class StartBox(private val service: AccessibilityService) {
    private val handler = android.os.Handler(service.mainLooper)
    /** NONE: no box had the cursor at the start. HERE: it has the cursor now. ELSEWHERE: on screen without the cursor. */
    enum class Place { NONE, HERE, ELSEWHERE, GONE }

    /** The box, or null when none had the cursor or the app doesn't show its boxes to accessibility services. */
    var node: AccessibilityNodeInfo? = null
        private set
    private var id: BoxId? = null
    /** Whether its window is wider than it is tall, which a turn changes. */
    private var wide: Boolean? = null
    /** Counts every box the keyboard connection started or finished with. */
    private var inputs = 0
    /** [inputs] at the start, or null without a keyboard connection. */
    private var startInputs: Int? = null
    private var startApp: String? = null
    /** Android made the screens anew (a turn, font size, dark mode, language) and the box wasn't seen since. */
    private var remade = false
    /** The box was gone at the last look with no turn to explain it: the person went to another screen. */
    private var left = false

    @RequiresApi(33)
    fun inputMethod(): InputMethod = object : InputMethod(service) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            inputs++
        }
        override fun onFinishInput() {
            super.onFinishInput()
            inputs++
        }
    }

    private fun connected() = Build.VERSION.SDK_INT >= 33 && service.inputMethod?.currentInputConnection != null
    private fun connectedApp() =
        if (Build.VERSION.SDK_INT >= 33) service.inputMethod?.currentInputEditorInfo?.packageName else null

    /** Takes the box with the cursor now. */
    fun begin() {
        startInputs = if (connected()) inputs else null
        startApp = if (startInputs != null) connectedApp() else null
        // A terminal's box isn't marked editable but does have a keyboard connection.
        val box = focused()?.takeIf { startInputs != null || isTextBox(it) }
        set(box, null)
        if (box == null) return
        // Its place in the window takes many calls into the app, so they never hold up the button.
        thread {
            val found = try { boxId(box, if (box.viewIdResourceName == null) orderOf(box) else null) } catch (_: Exception) { null }
            val w = isWide(box)
            handler.post { if (node === box) { id = found; wide = w } }
        }
    }

    private fun set(box: AccessibilityNodeInfo?, boxId: BoxId?) {
        node = box
        id = boxId
        wide = null
        remade = false
        left = false
    }

    fun screensRemade() {
        if (node == null) return
        // Already on another screen: its box made anew is not the one the dictation started in.
        if (!left) remade = true
        look()
    }

    /** Whether the box is still there, after a window opened or closed or the cursor moved. */
    fun look() {
        val box = node ?: return
        if (alive(box)) {
            left = false
            // The app kept its window through the turn.
            if (remade && wide != null) {
                val now = isWide(box)
                if (now != null && now != wide) { wide = now; remade = false }
            }
            return
        }
        if (!remade) { left = true; return }
        val root = try { service.rootInActiveWindow } catch (_: Exception) { null } ?: return
        // The turn itself can put Android's own windows in front for a moment.
        if (root.packageName?.toString() == "com.android.systemui") return
        val now = isWide(root)
        // The turned screen isn't laid out yet: the next look decides.
        if (now == null) return
        val again = if (wide != null && now != wide) remadeBox(root) else null
        Log.i(TAG, "The screen was made anew; the box is ${if (again == null) "not on it" else "there again"}")
        if (again == null) { remade = false; left = true; return }
        startInputs = null
        set(again.first, again.second)
        wide = now
    }

    fun place(): Place {
        val started = startInputs
        if (started != null && started == inputs && connected()) return Place.HERE
        if (node == null) {
            // No box to look up: only another app's box is surely another one.
            return if (started != null && connectedApp() != startApp) Place.GONE else Place.NONE
        }
        look()
        val box = node ?: return Place.GONE
        if (!alive(box)) return Place.GONE
        return if (focused() == box) Place.HERE else Place.ELSEWHERE
    }

    private fun alive(box: AccessibilityNodeInfo) = try { box.refresh() } catch (_: Exception) { false }

    private fun focused(): AccessibilityNodeInfo? = try {
        service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    } catch (_: Exception) {
        null
    }

    private fun isTextBox(node: AccessibilityNodeInfo) =
        node.isEditable || node.className?.toString()?.contains("EditText") == true

    /** The top of [box]'s window. Android doesn't list a new window at once, so not through [AccessibilityNodeInfo.getWindow]. */
    private fun top(box: AccessibilityNodeInfo) = generateSequence(box) { it.parent }.last()

    /**
     * Whether [node]'s window is wider than tall, or null when it has no size yet. From its size in its parent:
     * its place on the screen includes the turn's animation, which still shows the new window turned the old way.
     */
    @Suppress("DEPRECATION")
    private fun isWide(node: AccessibilityNodeInfo): Boolean? = try {
        val top = top(node)
        if (!top.refresh()) null
        else Rect().also { top.getBoundsInParent(it) }.let { if (it.isEmpty) null else it.width() > it.height() }
    } catch (_: Exception) {
        null
    }

    /** The text boxes under [root], from the top of its tree down. */
    private fun textBoxes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val boxes = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo) {
            if (isTextBox(node)) boxes.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it) }
        }
        walk(root)
        return boxes
    }

    /** Which text box [node] is in its window ([BoxId.order]), or null. */
    private fun orderOf(node: AccessibilityNodeInfo): Int? =
        top(node).let { textBoxes(it).indexOf(node).takeIf { i -> i >= 0 } }

    private fun boxId(node: AccessibilityNodeInfo, order: Int?) = BoxId(node.packageName?.toString(),
        node.viewIdResourceName, pathOf(node), if (Build.VERSION.SDK_INT >= 24) node.window?.title?.toString() else null,
        node.windowId.takeIf { it >= 0 }, order)

    /** The child number at each level from the window's top down to [node], or null when Android doesn't say. */
    private fun pathOf(node: AccessibilityNodeInfo): List<Int>? {
        val path = mutableListOf<Int>()
        var child = node
        while (true) {
            val parent = child.parent ?: return path.reversed()
            val index = (0 until parent.childCount).firstOrNull { parent.getChild(it) == child } ?: return null
            path.add(index)
            child = parent
        }
    }

    /** The box made again under [root], or null; never another chat's box with the same view ID ([SameBox.find]). */
    private fun remadeBox(root: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo, BoxId>? = try {
        val old = id
        if (old == null || root.packageName?.toString() != old.app) null
        else {
            // A box without a view ID is looked for among every text box, as the same numbered one (BoxId.order).
            val boxes = if (old.viewId != null) root.findAccessibilityNodeInfosByViewId(old.viewId) else textBoxes(root)
            val seen = boxes.mapIndexed { i, box -> boxId(box, if (old.viewId == null) i else null) }
            SameBox.find(old, seen, true)?.let { boxes[it] to seen[it] }
        }
    } catch (_: Exception) {
        null
    }

    private companion object { const val TAG = "PhoneWhisper" }
}
