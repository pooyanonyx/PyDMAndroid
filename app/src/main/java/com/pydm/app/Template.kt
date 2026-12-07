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
            throw TemplateError("'$name' نام معتبری برای متغیر نیست (حروف انگلیسی، عدد و _).")
        val s = start.trim()
        var e = end.trim()
        val stepText = step.trim().ifEmpty { "1" }
        if (s.isEmpty()) throw TemplateError("متغیر $nm: مقدار «شروع» خالی است.")

        if (s.contains(',')) {
            val items = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (items.isEmpty()) throw TemplateError("متغیر $nm: لیست مقدارها خالی است.")
            return items
        }
        val st = stepText.toIntOrNull()?.let { Math.abs(it) }
            ?: throw TemplateError("متغیر $nm: گام باید عدد صحیح باشد.")
        if (st == 0) throw TemplateError("متغیر $nm: گام نمی‌تواند صفر باشد.")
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
            throw TemplateError("متغیر $nm: شروع/پایان باید عدد صحیح یا یک حرف باشند (یا لیست با کاما در «شروع»).")
        val count = Math.abs(b - a) / st + 1
        if (count > MAX_BATCH_ITEMS) throw TemplateError("متغیر $nm دارای $count مقدار است؛ خیلی زیاد.")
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
    if (tpl.isEmpty()) throw TemplateError("اول قالب URL را وارد کنید.")
    val names = variables.map { it.name.trim() }
    if (names.toSet().size != names.size) throw TemplateError("دو متغیر نام یکسان دارند.")
    val used = (PLACEHOLDER_RE.findAll(tpl) + PLACEHOLDER_RE.findAll(ftpl)).map { it.groupValues[1] }.toSet()
    val missing = used - names.toSet()
    if (missing.isNotEmpty())
        throw TemplateError("متغیرهای تعریف‌نشده در قالب: " + missing.sorted().joinToString { "{$it}" })

    val warnings = ArrayList<String>()
    val active = variables.filter { it.name.trim() in used }
    variables.filter { it.name.trim() !in used }.forEach {
        warnings.add("متغیر '${it.name.trim()}' در قالب استفاده نشده و نادیده گرفته شد.")
    }
    if (active.isEmpty()) warnings.add("قالب متغیری ندارد؛ فقط یک لینک ساخته شد.")

    val lists = active.map { it.values() }
    var count = 1L
    for (l in lists) {
        count *= l.size
        if (count > MAX_BATCH_ITEMS) throw TemplateError("این کار $count دانلود می‌سازد (حداکثر $MAX_BATCH_ITEMS). بازه‌ها را کوچک‌تر کنید.")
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
