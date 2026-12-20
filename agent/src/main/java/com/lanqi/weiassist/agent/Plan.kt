package com.lanqi.weiassist.agent

import org.json.JSONArray
import org.json.JSONObject

/** One step of the agent's plan (its todo_write list). */
data class PlanItem(val content: String, val status: Status, val activeForm: String = "",
    /** What the user allowed or declined while this step was worked on (the app's record, not the model's). */
    val decisions: List<Decision> = emptyList(),
) {
    enum class Status(val id: String) {
        Pending("pending"), InProgress("in_progress"), Completed("completed");
        companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } }
    }

    fun toJson(): JSONObject = JSONObject().put("content", content).put("status", status.id)
        .apply { if (activeForm.isNotEmpty()) put("activeForm", activeForm) }
        .apply { if (decisions.isNotEmpty()) put("decisions", JSONArray(decisions.map { it.toJson() })) }
}

/**
 * The agent's plan: the list it keeps with todo_write (Pi's catalog tool, or DeepSeek Harness's own), each call the
 * whole list. Kept with the session and shown above the message box while steps remain.
 */
object Plan {
    /** A todo_write call's list; null when it isn't one (a malformed call leaves the plan as it was). */
    fun parse(args: JSONObject?): List<PlanItem>? = read(args, saved = false)

    /** [saved]: the app's own copy, with the user's decisions; a model's list can't claim any. */
    private fun read(args: JSONObject?, saved: Boolean): List<PlanItem>? {
        val a = args?.optJSONArray("todos") ?: return null
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val content = o.optString("content").trim().ifEmpty { return@mapNotNull null }
            PlanItem(content, PlanItem.Status.of(o.optString("status")) ?: PlanItem.Status.Pending, o.optString("activeForm").trim(),
                if (saved) o.optJSONArray("decisions")?.let { d -> (0 until d.length()).mapNotNull { Decision.fromJson(d.optJSONObject(it)) } }.orEmpty() else emptyList())
        }
    }

    fun toJson(items: List<PlanItem>) = JSONArray(items.map { it.toJson() })
    fun fromJson(a: JSONArray?): List<PlanItem> = read(JSONObject().put("todos", a ?: JSONArray()), saved = true).orEmpty()

    /** The model's new list [next] in place of [old]: steps with the same words keep the user's decisions, unless [old] was finished (then it's a new plan). */
    fun carry(old: List<PlanItem>, next: List<PlanItem>): List<PlanItem> =
        if (!open(old)) next else next.map { n -> old.firstOrNull { it.content == n.content }?.let { n.copy(decisions = it.decisions) } ?: n }

    /** The user decided [d]: kept with the step being worked on (else the next one). */
    fun decided(items: List<PlanItem>, d: Decision): List<PlanItem> {
        val i = items.indexOfFirst { it.status == PlanItem.Status.InProgress }.takeIf { it >= 0 }
            ?: items.indexOfFirst { it.status == PlanItem.Status.Pending }
        return if (i < 0) items else items.mapIndexed { k, p -> if (k == i) p.copy(decisions = (p.decisions + d).takeLast(MAX_DECISIONS)) else p }
    }

    private const val MAX_DECISIONS = 10

    /** Whether there is work left to show. */
    fun open(items: List<PlanItem>) = items.any { it.status != PlanItem.Status.Completed }

    /** What Pi's todo_write answers: how far along the plan is, and what is next. */
    fun answer(items: List<PlanItem>): String {
        if (items.isEmpty()) return "The plan is cleared."
        val done = items.count { it.status == PlanItem.Status.Completed }
        val now = items.firstOrNull { it.status == PlanItem.Status.InProgress }
        val busy = items.count { it.status == PlanItem.Status.InProgress }
        return buildString {
            append("Plan updated: $done of ${items.size} done.")
            if (now != null) append(" Now: ${now.content}.")
            if (busy > 1) append(" Note: $busy steps are in progress; keep one at a time.")
            if (done == items.size) append(" Every step is done.")
        }
    }
}
