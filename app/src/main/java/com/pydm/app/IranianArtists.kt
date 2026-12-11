package com.pydm.app

/**
 * Famous Iranian singers: Persian and Latin spellings of the same artist. Used to search every spelling at
 * once and for the "Add famous Iranian singers" button of the Hits page. The list only HELPS - any other
 * artist is searched normally, so it never limits what can be found.
 */
object IranianArtists {
    val GROUPS: List<List<String>> = listOf(
    listOf("گوگوش", "Googoosh", "Googush"),
    listOf("داریوش", "داریوش اقبالی", "Dariush", "Dariush Eghbali"),
    listOf("ابی", "ابراهیم حامدی", "Ebi", "Ebrahim Hamedi"),
    listOf("هایده", "Hayedeh"),
    listOf("مهستی", "Mahasti"),
    listOf("دلکش", "Delkash"),
    listOf("مرضیه", "Marzieh"),
    listOf("بنان", "غلامحسین بنان", "Banan", "Gholamhossein Banan"),
    listOf("معین", "Moein"),
    listOf("ستار", "Sattar"),
    listOf("عارف", "Aref"),
    listOf("شهرام شب پره", "Shahram Shabpareh"),
    listOf("کوروش یغمایی", "Kourosh Yaghmaei", "Kourosh Yaghmaie"),
    listOf("فریدون فروغی", "Fereydoun Foroughi", "Fereydoon Foroughi"),
    listOf("ویگن", "Viguen", "Vigen"),
    listOf("اندی", "اندی مددیان", "Andy", "Andy Madadian"),
    listOf("منصور", "Mansour"),
    listOf("سیاوش قمیشی", "Siavash Ghomayshi", "Siavash Ghomeishi"),
    listOf("شادمهر عقیلی", "شادمهر", "Shadmehr Aghili", "Shadmehr"),
    listOf("محسن چاوشی", "Mohsen Chavoshi"),
    listOf("محسن یگانه", "Mohsen Yeganeh"),
    listOf("محسن ابراهیم زاده", "Mohsen Ebrahimzadeh"),
    listOf("سیروان خسروی", "Sirvan Khosravi"),
    listOf("رضا صادقی", "Reza Sadeghi"),
    listOf("علی عبدالمالکی", "Ali Abdolmaleki"),
    listOf("بنیامین", "بنیامین بهادری", "Benyamin", "Benyamin Bahadori"),
    listOf("حامد همایون", "Hamed Homayoun"),
    listOf("احسان خواجه امیری", "Ehsan Khajeamiri", "Ehsan Khajehamiri"),
    listOf("همایون شجریان", "Homayoun Shajarian"),
    listOf("محمدرضا شجریان", "محمد رضا شجریان", "Mohammad Reza Shajarian", "Shajarian"),
    listOf("سالار عقیلی", "Salar Aghili"),
    listOf("علیرضا قربانی", "Alireza Ghorbani"),
    listOf("امیر تتلو", "تتلو", "Amir Tataloo", "Tataloo"),
    listOf("هیچکس", "هیچ کس", "Hichkas"),
    listOf("یاس", "Yas"),
    listOf("سیجل", "Sijal"),
    listOf("شاهین نجفی", "Shahin Najafi"),
    listOf("مهدی احمدوند", "Mehdi Ahmadvand"),
    listOf("رامین بیباک", "Ramin Bibak"),
    listOf("مسعود صادقلو", "Masoud Sadeghloo"),
    listOf("فرزاد فرزین", "Farzad Farzin"),
    listOf("بابک جهانبخش", "Babak Jahanbakhsh"),
    listOf("مهراد هیدن", "Mehrad Hidden"),
    listOf("پوبون", "Poobon"),
    listOf("بهنام بانی", "Behnam Bani"),
    listOf("ساسی مانکن", "ساسی", "Sasy Mankan", "Sasy"),
    listOf("مازیار فلاحی", "Maziar Fallahi", "Mazyar Fallahi"),
    listOf("آرش", "Arash"),
    listOf("لیلا فروهر", "Leila Forouhar"),
    listOf("علیرضا عصار", "Alireza Assar"),
    listOf("سینا سرلک", "Sina Sarlak"),
    listOf("سینا حجازی", "Sina Hejazi"),
    listOf("رضا پیشرو", "Reza Pishro"),
    listOf("کامران و هومن", "Kamran & Hooman", "Kamran and Hooman"),
    listOf("چارتار", "Chaartaar"),
    listOf("محسن نامجو", "Mohsen Namjoo"),
    listOf("ماکان بند", "Macan Band"),
    listOf("پازل بند", "Puzzle Band"),
    listOf("رضا بهرام", "Reza Bahram"),
    listOf("سامی بیگی", "Sami Beigi"),
    listOf("آرمین زارعی", "آرمین 2afm", "Armin 2AFM", "Armin Zareei"),
    listOf("مرتضی پاشایی", "Morteza Pashaei"),
    listOf("محمد علیزاده", "Mohammad Alizadeh"),
    listOf("رضا یزدانی", "Reza Yazdani"),
    listOf("امیرعباس گلاب", "Amirabbas Golab"),
    listOf("زد بازی", "Zedbazi"),
    listOf("خشایار اعتمادی", "Khashayar Etemadi"),
    listOf("علی لهراسبی", "Ali Lohrasbi"),
    )

    private val index: Map<String, Int> by lazy {
        val m = HashMap<String, Int>()
        GROUPS.forEachIndexed { i, g -> g.forEach { m.putIfAbsent(normText(it), i) } }
        m
    }

    /** Index of the group a typed name belongs to (exact, or a unique partial match like "chavoshi"). */
    fun groupOf(name: String): Int? {
        val n = normText(name)
        if (n.length < 2) return null
        index[n]?.let { return it }
        if (n.length >= 5) {
            val tokens = n.split(" ").toSet()
            val hits = index.filterKeys { key -> key.split(" ").toSet().containsAll(tokens) }.values.toSet()
            if (hits.size == 1) return hits.first()
        }
        return null
    }

    /** The typed name plus every known spelling (typed name first). */
    fun variants(name: String): List<String> {
        val typed = name.trim().replace(Regex("\\s+"), " ")
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        fun add(s: String) { val k = normText(s); if (k.isNotEmpty() && seen.add(k)) out.add(s) }
        add(typed)
        groupOf(typed)?.let { gi -> GROUPS[gi].forEach { add(it) } }
        return out.take(6)
    }

    /** One searchable name per artist (the Latin spelling when there is one). */
    fun famousNames(): List<String> = GROUPS.map { g -> g.firstOrNull { !hasPersian(it) } ?: g[0] }
}

/** "سامی بیگی, گوگوش" / one name per line -> unique names. */
fun splitArtistNames(text: String): List<String> {
    val out = ArrayList<String>()
    val seen = HashSet<String>()
    for (part in text.split(Regex("[\\n,;،؛|]+"))) {
        val p = part.trim().replace(Regex("\\s+"), " ")
        if (normText(p).isNotEmpty() && seen.add(normText(p))) out.add(p)
    }
    return out
}
