package com.lanqi.weiassist.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asking the user to allow a risky action (Send, Pay, Delete…) in several places at once: the overlay
 * card on the phone and, for a conversation from Telegram, buttons in that chat. Pure, so it is
 * unit-tested (ConfirmationsTest).
 */
object Confirmations {
    private const val HIDDEN_OK = "hiddenTapApps"
    /** The apps (packages) where a tap on a spot the app hides is never asked about: the user chose it on the card. */
    fun hiddenOk(prefs: android.content.SharedPreferences): Set<String> = prefs.getStringSet(HIDDEN_OK, null).orEmpty()
    fun allowHidden(prefs: android.content.SharedPreferences, app: String) = prefs.edit().putStringSet(HIDDEN_OK, hiddenOk(prefs) + app).apply()
    /**
     * Whether a button is pressed without asking: any but a payment by a workspace's [agent] the user lets act freely, and
     * for everyone a spot (no [label]) in an app of [hiddenOk].
     */
    fun free(label: String, app: String, hiddenOk: Set<String>, agent: Boolean) = agent && !isPayment(label) || label.isEmpty() && app in hiddenOk

    /** Ask again in every app. */
    fun askHidden(prefs: android.content.SharedPreferences) = prefs.edit().remove(HIDDEN_OK).apply()

    /**
     * Ask every one of [asks] at the same time; the first real answer wins and the other questions are
     * withdrawn (cancelled). An ask returns null when it can't ask (or failed): then the others decide.
     * Nobody can answer, no answer within [timeoutMs] (null: wait for ever), or [until] returns first (nobody needs to
     * answer any more): not allowed. [failed] is told why an ask failed.
     */
    suspend fun first(
        asks: List<suspend () -> Boolean?>, timeoutMs: Long? = null, until: (suspend () -> Unit)? = null, failed: (Exception) -> Unit = {},
    ): Boolean = coroutineScope {
        if (asks.isEmpty()) return@coroutineScope false
        val answers = Channel<Boolean?>(asks.size)
        val jobs = asks.map { ask ->
            launch {
                val a = try { ask() } catch (e: CancellationException) { throw e } catch (e: Exception) { failed(e); null }
                answers.send(a)
            }
        } + listOfNotNull(until?.let { end -> launch { end(); answers.send(false) } })
        try {
            val wait = suspend {
                var left = asks.size
                var answer: Boolean? = null
                while (answer == null && left > 0) { answer = answers.receive(); left-- }
                answer ?: false
            }
            (if (timeoutMs == null) wait() else withTimeoutOrNull(timeoutMs) { wait() }) ?: false
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    /**
     * A button that pays or orders: allowed only on the phone itself, never from a chat (whoever holds the
     * Telegram account shouldn't be able to spend the user's money with one tap). Same words as pi-host's RISKY.
     */
    fun isPayment(label: String) = label.length <= 20 && PAYMENT.containsMatchIn(label.trim())

    private val PAYMENT = Regex(
        "^(pay|buy|buy now|checkout|check out|place order|submit order|confirm order|confirm payment|transfer)\\b" +
            "|^(支付|付款|立即支付|确认支付|确认付款|去支付|购买|立即购买|马上抢|下单|提交订单|确认订单|结算|去结算|转账)",
        RegexOption.IGNORE_CASE,
    )
}
