package com.lanqi.weiassist.phone

/**
 * The pure rules of the phone tools, the same for every AI core: how a screen is read, what a button or a
 * field is called, which buttons are irreversible. [PhoneTools] applies them. No Android, so all of it is
 * unit-tested (PhoneToolsTest).
 */
object PhonePolicy {
    /** Phone actions in one task: a backstop, over an hour's work. A loop is meant to be stopped long before, see [STUCK_AFTER]. Notes don't count. */
    const val MAX_STEPS = 500

    /** Calls refused once a task is over, before it is ended: the model is to report instead, and may need telling twice. */
    const val LIMIT_REMINDERS = 5

    /** The same action this often in a row, with the screen the same each time: it doesn't work, and won't. */
    const val STUCK_AFTER = 10

    /** Likewise where the screen as read doesn't tell (a game, WeChat, a tap by pixels) and only the action can be compared: it may well work. */
    const val STUCK_AFTER_BLIND = 25

    /** Times a stuck model is told to try something else; if it still repeats itself, the task is over. */
    const val STUCK_REMINDERS = 3

    /**
     * Separates an action's result from the screen it left. A core that prunes old screens from its context
     * looks for it (Pi: pi-host phone-tools.ts `SCREEN_NOW`, which must stay equal).
     */
    const val SCREEN_NOW = "\n\nScreen now:\n"

    /** Fewer elements than this, and a screen can't be read: a game or a canvas is one or two. */
    const val READABLE = 3

    /** In a screen's text: a web page fills most of it, and none of what it shows can be read (a game on a canvas). */
    const val DRAWN_PAGE = "(the web page here can't be read as text: look at a picture of it)"

    const val STEP_LIMIT = "Step limit ($MAX_STEPS) reached: this was not done, and no more can be done in this task. " +
        "Don't call more tools. Report now: what you did and found, what is on the screen, what is left to do, and that a new message lets you go on from here."
    const val STUCK = "Not done: you have repeated this same action many times, and nothing shows that it works. Do something else: " +
        "take a screenshot, try another element or another way. If there is none, stop and tell the user what is in the way."
    const val STUCK_END = "Not done: you kept repeating an action that doesn't work, so no more can be done in this task. " +
        "Don't call more tools. Report now: what you did and found, what is on the screen, and where it got stuck."
    /** Steps in one call of `steps`: a game's turn, or a form. */
    const val MAX_BATCH = 20

    /** The longest one step of `steps` may wait, and `wait` without a place to watch. */
    const val MAX_PAUSE_MS = 5_000L

    /** Taps in one `tap_at`, in quick succession. */
    const val MAX_TAPS = 10

    /** Why `steps` leaves a step out: the user is asked about one call at a time, before it. */
    const val ASK_ALONE = "it may need the user's OK. Do this one by itself, with its own tool instead of native_steps"

    const val DECLINED = "The user declined this action. Stop and tell the user."

    /** Links that only show something, or prepare what the user still has to send: null if [url] is one, else why it isn't opened. */
    fun openable(url: String): String? {
        val scheme = url.substringBefore(':', "").lowercase()
        return if (scheme in LINKS && url.none { it.isISOControl() || it.isWhitespace() }) null
        else "This link can't be opened: it has to be a whole address without spaces that starts with ${LINKS.joinToString(", ") { "$it:" }}."
    }
    private val LINKS = listOf("https", "http", "geo", "market", "mailto", "tel", "smsto")

    private val ELEMENT = Regex("""^\[(\d+)]\s+(.*)$""")

    /** A read_screen's elements by id: `[id] Class "text" (description) flags @x,y` lines. */
    fun parseScreen(screen: String): Map<Int, String> = screen.lineSequence()
        .mapNotNull { ELEMENT.find(it) }
        .associate { it.groupValues[1].toInt() to it.groupValues[2] }

    private fun first(line: String, vararg patterns: Regex): String? =
        patterns.firstNotNullOfOrNull { p -> p.find(line)?.groupValues?.get(1)?.ifEmpty { null } }

    private val HINT = Regex("""hint="([^"]*)"""")
    private val TEXT = Regex(""""([^"]*)"""")
    private val DESCRIPTION = Regex("""\(([^)]*)\)""")
    private val VIEW_ID = Regex("""id=(\S+)""")

    /** A readable name for an input field from its read_screen line: hint, text, description or view id. */
    fun fieldName(line: String?): String = line?.let { first(it, HINT, TEXT, DESCRIPTION, VIEW_ID) } ?: "field"

    /** The button's own words from a read_screen line: its text, else its description. */
    fun labelOf(line: String): String = (first(line, TEXT, DESCRIPTION) ?: "").trim()

    // Button labels that mean "irreversible", in English and Chinese UIs (social, mail, shopping, payment).
    private val RISKY = Regex(
        "^(send|post|publish|reply|pay|buy|buy now|checkout|check out|place order|submit order|confirm order|confirm payment|delete|remove|transfer|submit)\\b" +
            "|^(发送|发布|回复|评论|支付|付款|立即支付|确认支付|确认付款|去支付|购买|立即购买|马上抢|下单|提交订单|确认订单|结算|去结算|删除|移除|转账|提交|确认收货)",
        RegexOption.IGNORE_CASE,
    )

    /** All of a line's words: its text, description and hint. */
    fun wordsOf(line: String): List<String> = listOf(TEXT, DESCRIPTION, HINT).mapNotNull { first(line, it)?.trim() }

    private val POSITION = Regex(""" @(-?\d+),(-?\d+)$""")
    /** Where an element is, as its line ends. */
    fun positionOf(line: String): String = POSITION.find(line)?.value.orEmpty()

    /** What stays the same about an element when its screen is read again. */
    fun sameness(line: String): String = line.replace(POSITION, "").split(' ').filter { it !in PASSING }.joinToString(" ")
    private val PASSING = setOf("focused", "checked", "unchecked")

    /** Long texts are content (an email subject in a list), not a command, so only short labels count. */
    fun risky(label: String): Boolean = label.isNotEmpty() && label.length <= 20 && RISKY.containsMatchIn(label.trim())
}
