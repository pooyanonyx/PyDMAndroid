package com.pydm.app

/** Variable template engine: https://example.com/season_{S}/episode_{E}.mp4 */
class TemplateError(msg: String) : Exception(msg)

const val MAX_BATCH_ITEMS = 20_000
val PLACEHOLDER_RE = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)\\}")

data class Variable(
    val name: String,
    val start: String = "1",
    val end: String = "",
    val step: String = "1",
    val pad: Int = 0
) {
    fun values(): List<String> {
        val nm = name.trim()
        if (!Regex("[A-Za-z_][A-Za-z0-9_]*").matches(nm))
            throw TemplateError("'$name' is not a valid variable name (English letters, digits and _).")
        val s = start.trim()
        var e = end.trim()
        val stepText = step.trim().ifEmpty { "1" }
        if (s.isEmpty()) throw TemplateError("Variable $nm: the 'start' value is empty.")

        if (s.contains(',')) {
            val items = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (items.isEmpty()) throw TemplateError("Variable $nm: the value list is empty.")
            return items
        }
        val st = stepText.toIntOrNull()?.let { Math.abs(it) }
            ?: throw TemplateError("Variable $nm: step must be an integer.")
        if (st == 0) throw TemplateError("Variable $nm: step cannot be zero.")
        if (e.isEmpty()) e = s

        if (s.length == 1 && e.length == 1 && s[0].isLetter() && e[0].isLetter()) {
            val a = s[0].code
            val b = e[0].code
            val seq = if (a <= b) (a..b step st) else (a downTo b step st)
            return seq.map { it.toChar().toString() }
        }
        val a = s.toLongOrNull()
        val b = e.toLongOrNull()
        if (a == null || b == null)
            throw TemplateError("Variable $nm: start/end must be integers or a single letter (or a comma-separated list in 'start').")
        val count = Math.abs(b - a) / st + 1
        if (count > MAX_BATCH_ITEMS) throw TemplateError("Variable $nm has $count values; too many.")
        val width = if (pad > 0) pad else autoWidth(s, e)
        val seq = if (a <= b) (a..b step st.toLong()) else (a downTo b step st.toLong())
        return seq.map { if (width > 0) it.toString().padStart(width, '0') else it.toString() }
    }

    private fun autoWidth(s: String, e: String): Int {
        val d = listOf(s, e).map { it.trimStart('+', '-') }
        return if (d.any { it.length > 1 && it.startsWith("0") }) d.maxOf { it.length } else 0
    }
}

data class BatchEntry(val url: String, val filename: String = "")

private fun substitute(t: String, map: Map<String, String>) =
    PLACEHOLDER_RE.replace(t) { map[it.groupValues[1]] ?: it.value }

/** The first variable is the outermost loop (changes slowest). Returns (entries, warnings). */
fun generateBatch(
    template: String,
    variables: List<Variable>,
    filenameTemplate: String = ""
): Pair<List<BatchEntry>, List<String>> {
    val tpl = template.trim()
    val ftpl = filenameTemplate.trim()
    if (tpl.isEmpty()) throw TemplateError("Enter the URL template first.")
    val names = variables.map { it.name.trim() }
    if (names.toSet().size != names.size) throw TemplateError("Two variables have the same name.")
    val used = (PLACEHOLDER_RE.findAll(tpl) + PLACEHOLDER_RE.findAll(ftpl)).map { it.groupValues[1] }.toSet()
    val missing = used - names.toSet()
    if (missing.isNotEmpty())
        throw TemplateError("Undefined variables in the template: " + missing.sorted().joinToString { "{$it}" })

    val warnings = ArrayList<String>()
    val active = variables.filter { it.name.trim() in used }
    variables.filter { it.name.trim() !in used }.forEach {
        warnings.add("Variable '${it.name.trim()}' is not used in the template and was ignored.")
    }
    if (active.isEmpty()) warnings.add("The template has no variables; only one link was created.")

    val lists = active.map { it.values() }
    var count = 1L
    for (l in lists) {
        count *= l.size
        if (count > MAX_BATCH_ITEMS) throw TemplateError("This would create $count downloads (max $MAX_BATCH_ITEMS). Make the ranges smaller.")
    }
    val activeNames = active.map { it.name.trim() }
    val entries = ArrayList<BatchEntry>()
    fun rec(depth: Int, cur: MutableMap<String, String>) {
        if (depth == lists.size) {
            val fname = if (ftpl.isNotEmpty()) sanitizeFilename(substitute(ftpl, cur)) else ""
            entries.add(BatchEntry(substitute(tpl, cur), fname))
            return
        }
        for (v in lists[depth]) {
            cur[activeNames[depth]] = v
            rec(depth + 1, cur)
        }
    }
    rec(0, HashMap())
    return entries to warnings
}
