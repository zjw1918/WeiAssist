package com.lanqi.weiassist.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The agent's eyes and hands in other apps. The user turns it on in Settings → Accessibility;
 * Android then lets it read the window content of the app in front and perform actions on it.
 * The cores' phone tools reach it through the ToolHost → PhoneTools → PhoneActions.
 */
class AgentAccessibilityService : AccessibilityService() {

    /** Elements from the latest read_screen of each display, by the id the model sees (one session per display). */
    private val nodesByDisplay = java.util.concurrent.ConcurrentHashMap<Int, Map<Int, AccessibilityNodeInfo>>()

    override fun onServiceConnected() { instance = this; _running.value = true; android.util.Log.d("AgentA11y", "connected") }
    /** Confirmation cards on screen now, with their answers. */
    private val openCards = java.util.concurrent.ConcurrentHashMap<android.view.View, CompletableDeferred<Boolean>>()

    override fun onDestroy() {
        // The service is going (turned off, or unbound by the system, e.g. while UI automation runs): a card
        // nobody can answer any more counts as "no", or the task waiting for it would wait forever.
        openCards.forEach { (card, answer) ->
            runCatching { getSystemService(WindowManager::class.java).removeView(card) }
            answer.complete(false)
        }
        openCards.clear()
        unwatch.run()
        // The system may start a new instance before the old one is destroyed; only the current one clears.
        if (instance === this) { instance = null; _running.value = false }
        super.onDestroy()
    }
    // ---- the user's touches -----------------------------------------------------------------------
    /** When a finger of the user's last came down on the phone's own screen (uptime), but for 小维助手 itself. */
    @Volatile var touchedAt = 0L
        private set
    private var watcher: android.view.View? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val unwatch = Runnable { watcher?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }; watcher = null }

    /**
     * Learn of the user's touches for the next minutes, while a task uses this screen. Android tells a window that something
     * else was touched, though not where. (A pixel, see-through, that takes no touch itself.)
     */
    suspend fun watchTouches() = withContext(Dispatchers.Main) {
        main.removeCallbacks(unwatch)
        main.postDelayed(unwatch, WATCH_MS)
        if (watcher != null) return@withContext
        val v = object : android.view.View(this@AgentAccessibilityService) {
            override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
                // The tasks' own taps and gestures come here too. They have no kind of tool; a finger has. (Not to be told by the
                // flag for accessibility's events: while a service may do gestures, a finger's pass through it and have it as well.)
                if (e.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE && e.getToolType(0) != android.view.MotionEvent.TOOL_TYPE_UNKNOWN && !ownAppInFront())
                    touchedAt = android.os.SystemClock.uptimeMillis()
                return false
            }
        }
        val lp = WindowManager.LayoutParams(
            1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START }
        runCatching { getSystemService(WindowManager::class.java).addView(v, lp) }.onSuccess { watcher = v }
    }

    /** When the app on the phone's own screen last changed (uptime). */
    fun changedAt(): Long = lastUiEvent[0] ?: 0L

    /** Time of the last UI change event per display, for [awaitIdle]. */
    private val lastUiEvent = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    /** Likewise of the last window that came or went: what it shows may take longer to follow. */
    private val lastWindowEvent = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    /** Which display each window is on (events only name their window). */
    private val windowDisplay = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName == packageName) return
        val opened = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        // The status bar (its clock, the network's speed) changes every second or so, whatever the app does.
        if (!opened && event.packageName == SYSTEM_UI && rootInActiveWindow?.packageName != SYSTEM_UI) return
        val display = displayOfWindow(event.windowId)
        val now = android.os.SystemClock.uptimeMillis()
        lastUiEvent[display] = now
        if (opened) lastWindowEvent[display] = now
    }

    private fun displayOfWindow(windowId: Int): Int {
        if (windowId < 0) return 0
        windowDisplay[windowId]?.let { return it }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val all = windowsOnAllDisplays
            for (i in 0 until all.size()) all.valueAt(i).forEach { w -> windowDisplay[w.id] = all.keyAt(i) }
            if (windowDisplay.size > 500) windowDisplay.clear() // window ids are not reused often; keep it small
        }
        return windowDisplay[windowId] ?: 0
    }

    /**
     * After an action that began at [since]: wait until [display] has changed and stopped changing (quiet for [quietMs],
     * longer after a new window), at most [maxMs]. When nothing has changed within [firstMs], nothing will. The times are
     * from traces on a phone (Android 12): the first event comes 90 to 220 ms after a tap, and Android holds events back
     * for 100 ms, so a shorter quiet would end between two of the same change.
     */
    suspend fun awaitIdle(display: Int = 0, since: Long = android.os.SystemClock.uptimeMillis(), firstMs: Long = 350, quietMs: Long = 250, maxMs: Long = 3_000) {
        val start = android.os.SystemClock.uptimeMillis()
        while (true) {
            val now = android.os.SystemClock.uptimeMillis()
            val last = lastUiEvent[display] ?: 0L
            val left = if (last < since) start + firstMs - now
                else last + (if ((lastWindowEvent[display] ?: 0L) >= since) quietMs + WINDOW_MS else quietMs) - now
            if (left <= 0 || now - start >= maxMs) return
            delay(left.coerceAtMost(25))
        }
    }

    /** After an app was started: wait until none of [before] is in front any more, but another one, at most [maxMs]. */
    suspend fun awaitLeft(before: Set<String>, maxMs: Long = 5_000) {
        val start = android.os.SystemClock.uptimeMillis()
        while (rootInActiveWindow?.packageName.let { it == null || it.toString() in before } && android.os.SystemClock.uptimeMillis() - start < maxMs) delay(50)
    }

    fun front(): CharSequence? = rootInActiveWindow?.packageName

    /** What is on [display] can't be read as text, as last seen: whether it is at rest, only pictures tell. */
    fun drawsItself(display: Int): Boolean = (nodesByDisplay[display]?.size ?: return false) < PhonePolicy.READABLE ||
        drawnPage[display].let { it != null && it == rootOf(display)?.windowId }

    /**
     * After an action settled: while [display] has no readable app window (one activity gone, the next not
     * drawn yet: events go quiet in between), wait for one, at most [maxMs]. Else the screen read with the
     * action's result is empty and the model spends a step reading it again.
     */
    suspend fun awaitWindow(display: Int, maxMs: Long = 2_000) {
        val start = android.os.SystemClock.uptimeMillis()
        while (rootOf(display) == null && android.os.SystemClock.uptimeMillis() - start < maxMs) kotlinx.coroutines.delay(100)
    }

    /**
     * After an action settled: while a large WebView on [display] is still empty (an email body, a web
     * page loading after the native screen went quiet), wait for its content, at most [maxMs].
     * [byPlace]: the action went to a place on the screen. A page that draws itself (a game) is played so, and never
     * has any content to wait for: once that has been waited for in vain, it isn't again.
     */
    suspend fun awaitContent(display: Int = 0, maxMs: Long = 3_000, byPlace: Boolean = false) {
        val start = android.os.SystemClock.uptimeMillis()
        if (!hasEmptyWebView(display)) { drawnPage.remove(display); return }
        val window = rootOf(display)?.windowId ?: return
        if (byPlace && drawnPage[display] == window) return
        while (android.os.SystemClock.uptimeMillis() - start < maxMs) {
            delay(150)
            if (!hasEmptyWebView(display)) { drawnPage.remove(display); awaitIdle(display, firstMs = 100, quietMs = 300, maxMs = 1_500); return }
        }
        drawnPage[display] = window
    }

    /** Per display: the window whose web page stayed empty for as long as [awaitContent] waits. */
    private val drawnPage = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    private fun hasEmptyWebView(display: Int): Boolean {
        val root = rootOf(display) ?: return false
        val screen = resources.displayMetrics.let { it.widthPixels.toLong() * it.heightPixels }
        val r = Rect()
        // Chrome puts boxes without a name around what a page draws, so having children says nothing.
        fun words(n: AccessibilityNodeInfo, depth: Int): Boolean = depth <= 40 && (0 until n.childCount).any { i ->
            n.getChild(i)?.let { c -> c.isVisibleToUser && (!c.text.isNullOrBlank() || !c.contentDescription.isNullOrBlank() || c.isEditable || words(c, depth + 1)) } == true
        }
        fun find(n: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 40 || !n.isVisibleToUser) return false
            // A big one only: a small empty web view (an ad slot) may stay empty.
            if (n.className?.endsWith("WebView") == true) { n.getBoundsInScreen(r); return r.width().toLong() * r.height() * 6 >= screen && !words(n, depth) }
            return (0 until n.childCount).any { i -> n.getChild(i)?.let { find(it, depth + 1) } == true }
        }
        return find(root, 0)
    }

    /** The top app window's content on [display] (a virtual one: no active window there for the system). */
    private fun rootOf(display: Int): AccessibilityNodeInfo? {
        if (display == 0) return rootInActiveWindow
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        val windows = windowsOnAllDisplays.get(display) ?: return null
        // Top first; a dialog is its own application window above the activity.
        return windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }?.root
    }
    /** Packages with an application window on [display] whose content can be read (top first). */
    fun appWindowPackages(display: Int): List<String> {
        if (android.os.Build.VERSION.SDK_INT < 30) return emptyList()
        val windows = windowsOnAllDisplays.get(display) ?: return emptyList()
        return windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { it.root?.packageName?.toString() }
    }

    override fun onInterrupt() {}

    fun ownAppInFront() = rootInActiveWindow?.packageName == packageName

    /** The notification shade or another panel of the system's is open (the lock screen is the system's too, but no panel). */
    fun panelInFront() = rootInActiveWindow?.packageName == SYSTEM_UI &&
        getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != true

    private fun isMain(display: Int) = display == 0

    // ---- eyes -------------------------------------------------------------------------------------
    /** [width]/[height]: the display's size (the phone's own screen when null). */
    fun readScreen(display: Int = 0, width: Int? = null, height: Int? = null): String {
        val nodes = HashMap<Int, AccessibilityNodeInfo>()
        nodesByDisplay[display] = nodes
        val root = rootOf(display) ?: return if (isMain(display)) "(screen not readable right now; wait and try again)"
            else "(nothing on this task's screen yet: use native_open_app)"
        // Never let the agent operate 小维助手 itself (its Stop / sign-out buttons, its own settings).
        if (root.packageName == packageName) return OWN_APP
        val size = resources.displayMetrics
        val out = StringBuilder("app: ${root.packageName}  screen: ${width ?: size.widthPixels}x${height ?: size.heightPixels}\n")
        var next = 1
        var omitted = 0
        val bounds = Rect()
        // [parentLabel]: the text the parent was listed with. Web pages often give a cell both a View and a
        // TextView with the same words: the second adds nothing but tokens.
        fun walk(n: AccessibilityNodeInfo, depth: Int, parentLabel: String) {
            // Each node is a call into the app: stop at the limit rather than walk a long page to count the rest.
            if (next > MAX_ELEMENTS) { omitted++; return }
            if (!n.isVisibleToUser) return
            // Password fields never leave the phone: the model only learns that one is there.
            val text = if (n.isPassword) (if (n.text.isNullOrEmpty()) "" else "•••• (hidden password)")
            else n.text?.toString()?.replace("\n", " ")?.take(120).orEmpty().ifBlank { "" }
            val desc = n.contentDescription?.toString()?.replace("\n", " ")?.take(80).orEmpty().ifBlank { "" }
            val hint = n.hintText?.toString().orEmpty()
            val label = text.ifEmpty { desc }
            val actionable = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            val repeat = !actionable && label.isNotEmpty() && label == parentLabel
            val useful = !repeat && (actionable || text.isNotEmpty() || desc.isNotEmpty())
            if (useful) {
                val id = next++
                nodes[id] = n
                val flags = buildList {
                    if (n.isClickable) add("clickable")
                    if (n.isEditable) add("editable")
                    if (n.isScrollable) add("scrollable")
                    if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
                    if (n.isFocused) add("focused")
                    if (n.isPassword) add("password")
                    n.viewIdResourceName?.substringAfter(":id/")?.let { add("id=$it") }
                }.joinToString(" ")
                out.append("[$id] ").append(n.className?.toString()?.substringAfterLast('.') ?: "View")
                if (text.isNotEmpty()) out.append(" \"").append(text).append('"')
                if (desc.isNotEmpty() && desc != text) out.append(" (").append(desc).append(')')
                if (hint.isNotEmpty() && hint != text) out.append(" hint=\"").append(hint).append('"')
                n.getBoundsInScreen(bounds)
                out.append(' ').append(flags).append(" @").append(bounds.centerX()).append(',').append(bounds.centerY()).append('\n')
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1, if (useful) label else parentLabel) }
        }
        walk(root, 0, "")
        if (hasEmptyWebView(display)) out.append(PhonePolicy.DRAWN_PAGE).append('\n')
        if (omitted > 0) out.append("(… more elements not listed; native_scroll or use native_screenshot)\n")
        return out.toString()
    }

    // ---- hands ------------------------------------------------------------------------------------
    private fun node(id: Int, display: Int = 0): AccessibilityNodeInfo {
        val n = nodesByDisplay[display]?.get(id) ?: error("no element [$id]; call native_read_screen again")
        check(n.packageName != packageName && (!isMain(display) || rootInActiveWindow?.packageName != packageName)) { OWN_APP }
        return n
    }

    /** The centre of element [id] (from the latest read_screen of [display]). */
    fun centerOf(id: Int, display: Int): Pair<Float, Float> = Rect().also(node(id, display)::getBoundsInScreen).let { it.exactCenterX() to it.exactCenterY() }

    /** [gesture]: how to tap a point on [display] when the element can't be clicked through accessibility. */
    suspend fun tap(id: Int, display: Int = 0, gesture: (suspend (Float, Float) -> Boolean)? = null): String {
        val n = node(id, display)
        var target: AccessibilityNodeInfo? = n
        while (target != null && !target.isClickable) target = target.parent
        // Chrome says yes to a click on a page's button and may do nothing (seen in Chrome 158): there, a finger's tap.
        val inPage = n.isVisibleToUser && generateSequence(n) { it.parent }.any { it.className?.endsWith("WebView") == true }
        if (!inPage && target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "tapped [$id]"
        // Not clickable through accessibility: tap its centre like a finger would.
        val r = Rect().also(n::getBoundsInScreen)
        if (gesture != null) return if (gesture(r.exactCenterX(), r.exactCenterY())) "tapped [$id] at ${r.centerX()},${r.centerY()}" else "tap on [$id] failed"
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val done = CompletableDeferred<Boolean>()
        val sent = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { done.complete(true) }
                override fun onCancelled(g: GestureDescription?) { done.complete(false) }
            }, null)
        if (!sent) return "tap on [$id] failed: gesture not accepted"
        return if (kotlinx.coroutines.withTimeoutOrNull(3_000) { done.await() } == true) "tapped [$id] at ${r.centerX()},${r.centerY()}" else "tap on [$id] failed"
    }

    fun typeText(id: Int, value: String, display: Int = 0): String {
        val n = node(id, display)
        if (!n.isEditable) return "[$id] is not editable"
        // On a virtual display, focusing would bring up the keyboard on the user's screen: set the text only.
        if (isMain(display)) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        return if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "typed into [$id]" else "could not type into [$id]"
    }

    /**
     * Type into the field that has input focus on the phone's own screen through the keyboard's connection, as
     * a keyboard does (Android 13+, flagInputMethodEditor): no element needed, so it works in apps that hide
     * their fields (WeChat), and any language. Inserts at the cursor; [submit] then sends the field's action.
     * The keyboard serves the focused window of the top display: the phone's own screen, or a session's
     * typing display while an app is moved there. [onlyIn]: type only if that app's field has the connection
     * (the user may have taken the focus back meanwhile, and their field must never get the agent's text).
     */
    fun typeIntoFocused(value: String, submit: Boolean, onlyIn: String? = null): String {
        if (android.os.Build.VERSION.SDK_INT < 33) return "typing without an element needs Android 13"
        val im = inputMethod ?: return "typing without an element is not available: turn the assistant off and on in Settings → Accessibility"
        val ic = im.currentInputConnection
        val info = im.currentInputEditorInfo
        if (ic == null || info == null || info.inputType == android.text.InputType.TYPE_NULL) return "no text field has focus: tap the field first, then type"
        if (info.packageName == packageName) return OWN_APP
        if (onlyIn != null && info.packageName != onlyIn) return "not typed: the keyboard is with another app (${info.packageName}), not $onlyIn"
        ic.commitText(value, 1, null)
        val typed = "typed at the cursor of the focused field (${info.packageName})"
        if (!submit) return typed
        val action = info.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        if (action != android.view.inputmethod.EditorInfo.IME_ACTION_NONE && action != android.view.inputmethod.EditorInfo.IME_ACTION_UNSPECIFIED &&
            info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0) {
            ic.performEditorAction(action)
        } else {
            val now = android.os.SystemClock.uptimeMillis()
            ic.sendKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER, 0))
            ic.sendKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER, 0))
        }
        return "$typed; pressed enter"
    }

    /** The app whose text field the keyboard's connection serves now (Android 13+), if any. */
    fun inputPackage(): String? =
        if (android.os.Build.VERSION.SDK_INT < 33) null
        else inputMethod?.takeIf { it.currentInputConnection != null }?.currentInputEditorInfo?.packageName

    /**
     * Run [paste] (which pastes into the focused field) with [value] on the clipboard, for apps that hide their
     * text fields from accessibility (WeChat). Afterwards the user's clip comes back if Android let us read it
     * (only while 小维助手 is in front), else the clipboard is cleared, so the agent's text doesn't linger there.
     */
    fun withClipboard(value: String, paste: () -> Boolean): Boolean {
        val cm = getSystemService(android.content.ClipboardManager::class.java) ?: return false
        val previous = runCatching { cm.primaryClip }.getOrNull()
        val clip = android.content.ClipData.newPlainText("WeiAssist", value)
        // Marked sensitive: the system's "copied" preview doesn't show the text.
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        if (runCatching { cm.setPrimaryClip(clip) }.isFailure) return false
        return try { paste() } finally {
            runCatching { if (previous != null) cm.setPrimaryClip(previous) else if (android.os.Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() }
        }
    }

    /**
     * Submit a text field, like the keyboard's Enter / Go / Search key (Android 11+): element [id], or the
     * focused text field when [id] is null. False if there is none or the app ignored it.
     */
    fun imeEnter(id: Int?, display: Int = 0): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        val n = if (id != null) node(id, display) else focusedInput(display) ?: return false
        n.refresh()
        return n.isEditable && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    /** The text field that has input focus on [display], if any. */
    private fun focusedInput(display: Int): AccessibilityNodeInfo? =
        rootOf(display)?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && it.packageName != packageName }

    fun scroll(id: Int, forward: Boolean, display: Int = 0): String {
        val n = if (id > 0) node(id, display) else nodesByDisplay[display]?.values?.firstOrNull { it.isScrollable } ?: return "nothing scrollable"
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return if (n.performAction(action)) "scrolled" else "could not scroll"
    }

    fun pressKey(key: String): String = when (key) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        else -> false
    }.let { if (it) "pressed $key" else "could not press $key" }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean = stroke(GestureDescription.StrokeDescription(path, 0, durationMs))

    private suspend fun stroke(vararg s: GestureDescription.StrokeDescription): Boolean {
        val done = CompletableDeferred<Boolean>()
        val sent = dispatchGesture(GestureDescription.Builder().apply { s.forEach(::addStroke) }.build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { done.complete(true) }
                override fun onCancelled(g: GestureDescription?) { done.complete(false) }
            }, null)
        return sent && kotlinx.coroutines.withTimeoutOrNull(s.maxOf { it.startTime + it.duration } + 3_000) { done.await() } == true
    }

    private fun checkNotOwnApp() = check(rootInActiveWindow?.packageName != packageName) { OWN_APP }

    /** Tap a screen point, like a finger (for things read_screen can't name; see screenshot), [times] in quick succession (2: a double tap). */
    suspend fun tapAt(x: Int, y: Int, times: Int = 1): String {
        checkNotOwnApp()
        val point = path(listOf(x.toFloat() to y.toFloat()))
        val taps = Array(times) { GestureDescription.StrokeDescription(point, it * (TAP_MS + TAP_GAP_MS), TAP_MS) }
        return if (stroke(*taps)) PhoneActions.tapped(x, y, times) else "tap at $x,$y failed"
    }

    private fun path(points: List<Pair<Float, Float>>) =
        Path().apply { points.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x, y) else lineTo(x, y) } }

    /**
     * Several fingers at once, see [Finger]. A stroke has one speed, so where a finger stops and stays, the gesture is cut
     * in parts; those still down go on with their strokes and are never lifted between. Android (12, ColorOS) refuses a
     * part in which a new finger comes down at the very moment the others go on: it comes a little later then.
     */
    suspend fun gesture(fingers: List<Finger>): String {
        checkNotOwnApp()
        val strokes = HashMap<Finger, GestureDescription.StrokeDescription>()
        for ((from, to) in Finger.cuts(fingers).zipWithNext()) {
            val down = fingers.filter { it.startMs < to && it.endMs > from }
            if (down.isEmpty()) { delay(to - from); continue }
            val others = down.any(strokes::containsKey)
            for (f in down) {
                val (start, end) = maxOf(f.startMs, from) to minOf(f.endMs, to)
                val way = path(f.between(start, end))
                val goesOn = f.endMs > to
                val late = if (others && start == from && f !in strokes) LATE_MS else 0
                strokes[f] = strokes[f]?.continueStroke(way, 0, end - start, goesOn)
                    ?: GestureDescription.StrokeDescription(way, start - from + late, end - start - late, goesOn)
            }
            if (!stroke(*down.map(strokes::getValue).toTypedArray())) return "gesture failed"
        }
        return PhoneActions.gestured(fingers)
    }

    /**
     * Press at x1,y1, move to x2,y2 over [moveMs], keep the finger there [holdMs], then lift: a virtual joystick held
     * in one direction, a slider, drag and drop. The hold continues the same stroke, so the finger never lifts between.
     */
    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, moveMs: Long, holdMs: Long): String {
        checkNotOwnApp()
        val move = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); if (x1 != x2 || y1 != y2) lineTo(x2.toFloat(), y2.toFloat()) }
        val first = GestureDescription.StrokeDescription(move, 0, moveMs, holdMs > 0)
        val ok = stroke(first) && (holdMs <= 0 || stroke(first.continueStroke(Path().apply { moveTo(x2.toFloat(), y2.toFloat()) }, 0, holdMs, false)))
        return if (ok) PhoneActions.dragged(x1, y1, x2, y2, holdMs) else "drag failed"
    }

    suspend fun longPress(id: Int, ms: Long): String {
        val r = Rect().also(node(id)::getBoundsInScreen)
        return if (gesture(Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, ms)) "long-pressed [$id]" else "long press failed"
    }

    suspend fun longPressAt(x: Int, y: Int, ms: Long): String {
        checkNotOwnApp()
        return if (gesture(path(listOf(x.toFloat() to y.toFloat())), ms)) "long-pressed at $x,$y" else "long press failed"
    }

    /** All the words of element [id] and what is in it: the screen's list shortens long ones. */
    fun textOf(id: Int, display: Int = 0): String {
        val out = StringBuilder()
        fun walk(n: AccessibilityNodeInfo) {
            if (out.length > MAX_TEXT) return
            val own = if (n.isPassword) "(hidden password)" else (n.text ?: n.contentDescription)?.toString().orEmpty()
            if (own.isNotBlank()) out.append(own.trim()).append('\n')
            for (i in 0 until n.childCount) n.getChild(i)?.let(::walk)
        }
        walk(node(id, display))
        return when {
            out.isBlank() -> "[$id] has no text"
            out.length > MAX_TEXT -> out.substring(0, MAX_TEXT) + "\n(… more not shown)"
            else -> out.toString().trimEnd()
        }
    }

    /** Swipe the content: "up" shows what is below (like scrolling down a feed), "down" what is above. */
    suspend fun swipe(direction: String, fraction: Float): String {
        checkNotOwnApp()
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val f = fraction.coerceIn(0.2f, 0.8f)
        val (x1, y1, x2, y2) = when (direction) {
            "up" -> listOf(w / 2, h * (0.5f + f / 2), w / 2, h * (0.5f - f / 2))
            "down" -> listOf(w / 2, h * (0.5f - f / 2), w / 2, h * (0.5f + f / 2))
            "left" -> listOf(w * (0.5f + f / 2), h / 2, w * (0.5f - f / 2), h / 2)
            "right" -> listOf(w * (0.5f - f / 2), h / 2, w * (0.5f + f / 2), h / 2)
            else -> return "direction must be up, down, left or right"
        }
        val ok = gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 350)
        return if (ok) "swiped $direction" else "swipe failed"
    }

    /** The package in front on [display], or "" when that can't be told. */
    fun frontApp(display: Int = 0): String = rootOf(display)?.packageName?.toString().orEmpty()

    /** What a tap at (x, y) on [display] would hit: the text of the clickable element there (for the confirm hook). */
    fun labelAt(x: Int, y: Int, display: Int = 0): String {
        val root = rootOf(display) ?: return ""
        val r = Rect()
        fun find(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            n.getBoundsInScreen(r)
            if (!r.contains(x, y) || !n.isVisibleToUser) return null
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { c -> find(c)?.let { return it } }
            return n
        }
        var hit = find(root)
        // Collect the words on the tapped element and its clickable ancestor.
        val words = mutableListOf<String>()
        while (hit != null) {
            listOfNotNull(hit.text?.toString(), hit.contentDescription?.toString()).filter { it.isNotBlank() }.forEach(words::add)
            if (hit.isClickable) break
            hit = hit.parent
        }
        return words.firstOrNull { it.length <= 20 } ?: words.firstOrNull().orEmpty()
    }

    /** A JPEG of the screen, scaled to [maxWidth], as base64; or an explanation when not allowed. */
    suspend fun screenshot(maxWidth: Int = 720): String =
        shot(size = { w, h -> Shot.scaled(w, h, maxWidth) }).fold({ it.jpegBase64 }, { it.message.orEmpty() })

    /** The screen as a [Shot] of the [size] it gives for the screen's (the model's by default); a failure's message says why it can't be had. */
    suspend fun shot(area: Shot.Area? = null, size: (Int, Int) -> Pair<Int, Int> = Shot::forModel): Result<Shot> {
        val full = capture().getOrElse { return Result.failure(it) }
        if (area != null) return Result.success(closeUp(full, area))
        val (w, h) = size(full.width, full.height)
        return Result.success(shotOf(full, lookOf(full), w to h))
    }

    /** What the model gets of the picture [full]. */
    fun shotOf(full: android.graphics.Bitmap, look: Look, size: Pair<Int, Int> = Shot.forModel(full.width, full.height)): Shot {
        val (w, h) = size
        return Shot(jpeg(android.graphics.Bitmap.createScaledBitmap(full, w, h, true)), full.width, full.height, w, h, look)
    }

    /** The screen's picture and its colours now, or null when it can't be captured. */
    suspend fun picture(): Pair<android.graphics.Bitmap, Look>? = capture().getOrNull()?.let { withContext(Dispatchers.Default) { it to lookOf(it) } }

    /** The screen's colours now, or null when it can't be captured. */
    suspend fun look(): Look? = capture().getOrNull()?.let { withContext(Dispatchers.Default) { lookOf(it).also { _ -> it.recycle() } } }

    /** The screen's picture, full size. Android allows one every third of a second (one a second before 12): one asked for too soon is asked for again. */
    private suspend fun capture(): Result<android.graphics.Bitmap> {
        checkNotOwnApp()
        if (android.os.Build.VERSION.SDK_INT < 30) return Result.failure(IllegalStateException("error: screenshots need Android 11+"))
        for (i in 1..CAPTURE_TRIES) {
            val (picture, error) = captureOnce()
            if (picture != null) return Result.success(picture)
            if (error != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) break
            delay(350)
        }
        return Result.failure(IllegalStateException("error: the screen can't be captured (protected window, or too soon after the last screenshot)"))
    }

    @androidx.annotation.RequiresApi(30)
    private suspend fun captureOnce(): Pair<android.graphics.Bitmap?, Int> {
        val result = CompletableDeferred<Pair<android.graphics.Bitmap?, Int>>()
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                val hw = android.graphics.Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                result.complete(hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false) to 0)
                s.hardwareBuffer.close()
            }
            // e.g. a secure window (payment, password manager): the system refuses, and that is right.
            override fun onFailure(errorCode: Int) { result.complete(null to errorCode) }
        })
        return kotlinx.coroutines.withTimeoutOrNull(5_000) { result.await() } ?: (null to 0)
    }

    fun openApp(intent: Intent) {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    // ---- asking the user --------------------------------------------------------------------------
    /**
     * A confirmation card drawn on top of whatever app is in front. Accessibility services may add
     * TYPE_ACCESSIBILITY_OVERLAY windows without the "display over other apps" permission. On the main thread, whoever
     * asks: only Pi's calls come there by themselves, and Android doesn't add a window from a thread without a looper.
     * With [onAlways] it has a third button, which calls it and allows.
     */
    suspend fun confirm(title: String, session: String, detailLabel: String, detail: String, danger: Boolean, onAlways: (() -> Unit)? = null): Boolean = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        val wm = getSystemService(WindowManager::class.java)
        val card = ConfirmCard.build(this@AgentAccessibilityService, title, session, detailLabel, detail, danger, onAlways) { answer.complete(it) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Not focusable: taking focus would close the app's keyboard and move its Send button, so the
            // tap the user allows would land somewhere else. Its buttons still take touches.
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM }
        wm.addView(card, lp)
        openCards[card] = answer
        try { answer.await() } finally {
            if (openCards.remove(card) != null) runCatching { wm.removeView(card) }
            delay(150)
        }
    }

    companion object {
        private fun jpeg(b: android.graphics.Bitmap): String = java.io.ByteArrayOutputStream()
            .also { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray().let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }

        /** Part [area] of the screen as pictured in [full], as large as the model's pictures may be. */
        fun closeUp(full: android.graphics.Bitmap, area: Shot.Area): Shot {
            val a = area.within(full.width, full.height)
            val (w, h) = a.size()
            val part = android.graphics.Bitmap.createBitmap(full, a.x, a.y, a.w, a.h)
            return Shot(jpeg(android.graphics.Bitmap.createScaledBitmap(part, w, h, true)), full.width, full.height, w, h, lookOf(full), a)
        }

        private const val LATE_MS = 10L
        private const val WINDOW_MS = 100L
        /** Without an action on this screen for so long, its touches are nobody's concern. */
        private const val WATCH_MS = 5 * 60_000L
        private const val SYSTEM_UI = "com.android.systemui"
        const val TAP_MS = 60L
        /** Between the taps of a double tap: Android takes 40 to 300 ms as one. */
        const val TAP_GAP_MS = 80L
        private const val MAX_TEXT = 8_000
        private const val MAX_ELEMENTS = 220
        private const val CAPTURE_TRIES = 4

        /** [picture] of a [screenW] x [screenH] screen as a [Look]. */
        fun lookOf(picture: android.graphics.Bitmap, screenW: Int = picture.width, screenH: Int = picture.height): Look {
            val (w, h) = Look.size(screenW, screenH)
            // Halved step by step: scaled down at once, a cell would be a pixel or two of its area, and flicker.
            var small = picture
            while (small.width > w * 2) small = android.graphics.Bitmap.createScaledBitmap(small, small.width / 2, maxOf(1, small.height / 2), true)
            small = android.graphics.Bitmap.createScaledBitmap(small, w, h, true)
            return Look(w, h, IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }, screenW, screenH)
        }
        private const val OWN_APP =
            "The assistant app itself is in front (the user is looking at it). Do not operate it. " +
                "Use native_open_app to go back to the app you were working in, or stop and report to the user."

        /** The running service, or null when the user hasn't turned it on. */
        @Volatile var instance: AgentAccessibilityService? = null
            private set
        private val _running = kotlinx.coroutines.flow.MutableStateFlow(false)
        /** Whether the service is connected; observed by the UI so the "turn on accessibility" hint updates live. */
        val running: kotlinx.coroutines.flow.StateFlow<Boolean> = _running
    }
}
