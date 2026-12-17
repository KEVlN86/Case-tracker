package one.burts.casetracker

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

data class Case(
    val id: Int, val name: String, val opponent: String?, val opponentRep: String?, val ref: String?,
    val type: String?, val stage: String, val estValue: Double?, val offer: Double?, val paid: Double?,
    val nextStep: String?, val notes: String?, val needsCheck: String?,
) {
    val closed get() = stage == "Resolved" || stage == "Dropped"
}

data class Deadline(
    val id: Int, val caseId: Int?, val date: String, val time: String?, val label: String,
    val kind: String?, val done: Boolean, val source: String?,
)

data class Todo(
    val id: Int, val caseId: Int?, val text: String, val due: String?, val done: Boolean, val source: String?,
)

data class Corr(
    val id: Int, val caseId: Int, val date: String, val direction: String, val party: String?,
    val method: String?, val summary: String, val fileName: String?, val source: String?,
)

data class Money(val id: Int, val caseId: Int, val date: String, val kind: String, val amount: Double, val note: String?)

data class AllData(
    val cases: List<Case>, val deadlines: List<Deadline>, val todos: List<Todo>,
    val correspondence: List<Corr>, val money: List<Money>, val stages: List<String>, val serverTime: String,
) {
    fun case(id: Int?) = cases.firstOrNull { it.id == id }
    fun caseName(id: Int?) = case(id)?.name ?: "General"
    fun nextDeadline(caseId: Int) = deadlines.filter { it.caseId == caseId && !it.done }.minByOrNull { it.date }

    /** Open deadlines and dated to-dos, soonest first. */
    fun upcoming(withinDays: Long = 100000): List<Item> =
        (deadlines.filter { !it.done }.map { Item.D(it) } + todos.filter { !it.done && it.due != null }.map { Item.T(it) })
            .filter { daysUntil(it.date) <= withinDays }
            .sortedBy { it.date }

    companion object {
        fun parse(raw: String): AllData {
            val o = JSONObject(raw)
            fun arr(k: String): List<JSONObject> = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
            return AllData(
                cases = arr("cases").map {
                    Case(it.getInt("id"), it.getString("name"), it.s("opponent"), it.s("opponent_rep"), it.s("ref"), it.s("type"),
                        it.s("stage") ?: "Pre-action", it.d("est_value"), it.d("offer"), it.d("paid"), it.s("next_step"), it.s("notes"), it.s("needs_check"))
                },
                deadlines = arr("deadlines").map {
                    Deadline(it.getInt("id"), it.i("case_id"), it.getString("date"), it.s("time"), it.getString("label"), it.s("kind"), it.optInt("done") == 1, it.s("source"))
                },
                todos = arr("todos").map {
                    Todo(it.getInt("id"), it.i("case_id"), it.getString("text"), it.s("due"), it.optInt("done") == 1, it.s("source"))
                },
                correspondence = arr("correspondence").map {
                    Corr(it.getInt("id"), it.getInt("case_id"), it.getString("date"), it.s("direction") ?: "in", it.s("party"), it.s("method"),
                        it.getString("summary"), it.s("file_name"), it.s("source"))
                },
                money = arr("money").map {
                    Money(it.getInt("id"), it.getInt("case_id"), it.getString("date"), it.getString("kind"), it.getDouble("amount"), it.s("note"))
                },
                stages = o.optJSONArray("stages")?.let { a -> (0 until a.length()).map { a.getString(it) } }
                    ?: listOf("Pre-action", "Response", "Issued / escalated", "Mediation / negotiation", "Hearing / decision", "Resolved", "Dropped"),
                serverTime = o.optString("server_time", ""),
            )
        }
    }
}

sealed class Item {
    abstract val date: String
    abstract val label: String
    abstract val caseId: Int?
    abstract val done: Boolean
    abstract val key: String

    data class D(val d: Deadline) : Item() {
        override val date get() = d.date
        override val label get() = d.label + (d.time?.let { " ($it)" } ?: "")
        override val caseId get() = d.caseId
        override val done get() = d.done
        override val key get() = "d:${d.id}:${d.date}"
    }

    data class T(val t: Todo) : Item() {
        override val date get() = t.due!!
        override val label get() = t.text
        override val caseId get() = t.caseId
        override val done get() = t.done
        override val key get() = "t:${t.id}:${t.due}"
    }
}

private fun JSONObject.s(k: String): String? = if (!has(k) || isNull(k)) null else optString(k).ifBlank { null }
private fun JSONObject.d(k: String): Double? = if (!has(k) || isNull(k)) null else optDouble(k).takeIf { !it.isNaN() }
private fun JSONObject.i(k: String): Int? = if (!has(k) || isNull(k)) null else optInt(k)

fun jsonOf(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }

// ---------- dates ----------
fun parseDate(iso: String): LocalDate = LocalDate.parse(iso.take(10))
fun daysUntil(iso: String): Long = ChronoUnit.DAYS.between(LocalDate.now(), parseDate(iso))

private fun suffix(n: Int) = if (n % 100 in 11..13) "th" else when (n % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }

/** "Tue 22nd December 2026"; short = "22nd Dec" (year only if not this year). */
fun ord(iso: String?, day: Boolean = false, short: Boolean = false): String {
    if (iso.isNullOrBlank()) return ""
    val d = parseDate(iso)
    val month = d.month.getDisplayName(if (short) TextStyle.SHORT else TextStyle.FULL, Locale.UK)
    val dow = if (day) d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.UK) + " " else ""
    val year = if (short && d.year == LocalDate.now().year) "" else " ${d.year}"
    return "$dow${d.dayOfMonth}${suffix(d.dayOfMonth)} $month$year"
}

fun dueText(iso: String): String {
    val n = daysUntil(iso)
    return when {
        n < -1 -> "${-n} days overdue"
        n == -1L -> "1 day overdue"
        n == 0L -> "Today"
        n == 1L -> "Tomorrow"
        else -> "$n days"
    }
}

fun money(v: Double?): String {
    if (v == null) return "–"
    return if (v % 1.0 == 0.0) "£" + String.format(Locale.UK, "%,.0f", v) else "£" + String.format(Locale.UK, "%,.2f", v)
}
