package com.brick.launcher

/**
 * The 초성 (initial consonants) of an app name as a Korean speaker would read it, so that English
 * apps are filed and searched with Korean ones: PropertyGuru → ㅍㄹㅍㅌㄱㄹ (프로퍼티구루),
 * Gmail → ㅈㅁㅇ (지메일), Slack → ㅅㄹ (슬랙), ChatGPT → ㅊㅈㅍㅌ.
 *
 * English is read with a small set of rules: every consonant that starts a Korean syllable
 * gives its initial (consonant clusters get an inserted ㅡ, so both count), a consonant after
 * a vowel and before another consonant/the end is a final (받침) and is skipped, and a word that
 * starts with an unpronounceable pair (Gm…, Xb…) or is a short all-caps acronym is spelled
 * letter by letter (지, 엑스, 비…).
 */
object KoreanReading {

    private val CHO = charArrayOf(
        'ㄱ', 'ㄲ', 'ㄴ', 'ㄷ', 'ㄸ', 'ㄹ', 'ㅁ', 'ㅂ', 'ㅃ', 'ㅅ', 'ㅆ', 'ㅇ', 'ㅈ', 'ㅉ', 'ㅊ', 'ㅋ', 'ㅌ', 'ㅍ', 'ㅎ'
    )

    /** The 14 index letters (double consonants fold into their base). */
    val INDEX = listOf('ㄱ', 'ㄴ', 'ㄷ', 'ㄹ', 'ㅁ', 'ㅂ', 'ㅅ', 'ㅇ', 'ㅈ', 'ㅊ', 'ㅋ', 'ㅌ', 'ㅍ', 'ㅎ')

    fun isHangul(c: Char) = c.code in 0xAC00..0xD7A3
    fun isJamo(c: Char) = c in 'ㄱ'..'ㅎ'

    fun base(c: Char): Char = when (c) {
        'ㄲ' -> 'ㄱ'; 'ㄸ' -> 'ㄷ'; 'ㅃ' -> 'ㅂ'; 'ㅆ' -> 'ㅅ'; 'ㅉ' -> 'ㅈ'; else -> c
    }

    /** Index letter for the list section, or '#' for names that start with a digit/symbol. */
    fun section(name: String): Char {
        val first = initials(name).firstOrNull() ?: return '#'
        return if (isJamo(first)) base(first) else '#'
    }

    /** 초성 string of the whole name (digits/symbols kept as-is, spaces dropped). */
    fun initials(name: String): String = buildString {
        for (word in name.split(' ', '-', '_', '.', '(', ')', '·', ':', '&', '+').filter { it.isNotBlank() }) {
            var i = 0
            while (i < word.length) {
                val c = word[i]
                when {
                    isHangul(c) -> { append(CHO[(c.code - 0xAC00) / 588]); i++ }
                    c.lowercaseChar() in 'a'..'z' -> {
                        var j = i
                        while (j < word.length && word[j].lowercaseChar() in 'a'..'z') j++
                        append(english(word.substring(i, j)))
                        i = j
                    }
                    c.isDigit() -> { append(c); while (i < word.length && word[i].isDigit()) i++ }
                    else -> i++
                }
            }
        }
    }

    private const val VOWELS = "aeiouy"

    // Korean names of the letters, as initials of their reading (B = 비, X = 엑스 → ㅇㅅ...).
    private val LETTER = mapOf(
        'a' to "ㅇ", 'b' to "ㅂ", 'c' to "ㅆ", 'd' to "ㄷ", 'e' to "ㅇ", 'f' to "ㅇㅍ", 'g' to "ㅈ",
        'h' to "ㅇㅇㅊ", 'i' to "ㅇ", 'j' to "ㅈㅇ", 'k' to "ㅋㅇ", 'l' to "ㅇ", 'm' to "ㅇ", 'n' to "ㅇ",
        'o' to "ㅇ", 'p' to "ㅍ", 'q' to "ㅋ", 'r' to "ㅇ", 's' to "ㅇㅅ", 't' to "ㅌ", 'u' to "ㅇ",
        'v' to "ㅂㅇ", 'w' to "ㄷㅂㅇ", 'x' to "ㅇㅅ", 'y' to "ㅇㅇ", 'z' to "ㅈ",
    )

    // Pairs that open an English syllable naturally; anything else at the start is spelled.
    private val CLUSTERS = setOf(
        "bl", "br", "ch", "cl", "cr", "dr", "dw", "fl", "fr", "gl", "gr", "gh", "kl", "kn", "kr",
        "ph", "pl", "pr", "ps", "sc", "sh", "sk", "sl", "sm", "sn", "sp", "sq", "st", "sw", "th",
        "tr", "tw", "wh", "wr", "qu", "ts", "zh",
    )

    private fun english(raw: String): String {
        // Acronyms (KB, SKT, YTN) and single letters (X) are read letter by letter.
        if (raw.length <= 4 && raw.length > 0 && raw.all { it.isUpperCase() }) {
            return raw.lowercase().map { LETTER[it] ?: "" }.joinToString("")
        }
        // CamelCase splits into words: ChatGPT → Chat + GPT, PropertyGuru → Property + Guru.
        val parts = Regex("[A-Z]{2,}(?=[A-Z][a-z]|$)|[A-Z]?[a-z]+|[A-Z]+").findAll(raw).map { it.value }.toList()
        if (parts.size > 1) return parts.joinToString("") { english(it) }
        return word(raw.lowercase())
    }

    private fun word(w0: String): String {
        if (w0.isEmpty()) return ""
        // Start that can't be pronounced as one syllable (gmail, xbox, mbti): spell the letter.
        if (w0.length >= 2 && w0[0] !in VOWELS && w0[1] !in VOWELS && w0.substring(0, 2) !in CLUSTERS) {
            return (LETTER[w0[0]] ?: "") + word(w0.substring(1))
        }
        var w = w0
            .replace("tion", "sion").replace("ph", "f").replace("sh", "s").replace("ck", "k")
            .replace("wh", "w").replace("qu", "kw").replace("x", "ks")
        // Non-rhotic r: silent before a consonant or at the end (discord 디스코드, uber 우버).
        w = Regex("r(?=[^aeiouy]|$)").replace(w, "")
        val out = StringBuilder()
        var i = 0
        while (i < w.length) {
            val c = w[i]
            val next = w.getOrNull(i + 1)
            if (c in VOWELS) {
                // A word-initial vowel is a syllable on its own (오, 아이) → ㅇ.
                if (i == 0) out.append('ㅇ')
                i++
                continue
            }
            if (c == 'c' && next == 'h') { addInitial(out, w, i, 'ㅊ', 2); i += 2; continue }
            if (c == 't' && next == 'h') { addInitial(out, w, i, 'ㅅ', 2); i += 2; continue }
            if (c == 'n' && next == 'g') { i += 2; continue } // 받침 ㅇ
            val jamo = when (c) {
                'b', 'v' -> 'ㅂ'
                'c' -> if (next != null && next in "eiy") 'ㅅ' else 'ㅋ'
                'd' -> 'ㄷ'
                'f', 'p' -> 'ㅍ'
                'g' -> if (next == 'e') 'ㅈ' else 'ㄱ'
                'h' -> 'ㅎ'
                'j', 'z' -> 'ㅈ'
                'k', 'q' -> 'ㅋ'
                'l', 'r' -> 'ㄹ'
                'm' -> 'ㅁ'
                'n' -> 'ㄴ'
                's' -> 'ㅅ'
                't' -> 'ㅌ'
                'w' -> 'ㅇ'
                else -> null
            }
            if (jamo != null) addInitial(out, w, i, jamo, 1)
            i++
        }
        return out.toString()
    }

    /**
     * A consonant is a final (받침, not an initial) when it follows a vowel and is followed by
     * another consonant or the end of the word, and is one Korean keeps as a final.
     */
    private fun addInitial(out: StringBuilder, w: String, i: Int, jamo: Char, len: Int) {
        val prevVowel = i > 0 && w[i - 1] in VOWELS
        val after = w.getOrNull(i + len)
        val beforeConsonantOrEnd = after == null || after !in VOWELS
        val canBeFinal = w[i] in "kgmnlptbd" && len == 1
        if (prevVowel && beforeConsonantOrEnd && canBeFinal) return
        out.append(jamo)
    }

    /**
     * Does [query] match [name] by 초성? True when the query is made only of jamo (ㄱ…ㅎ) and the
     * name's 초성 string contains it.
     */
    fun matchesInitials(name: String, query: String): Boolean {
        val q = query.filter { !it.isWhitespace() }
        if (q.isEmpty() || !q.all { isJamo(it) }) return false
        val ini = initials(name)
        return ini.contains(q) || ini.map { base(it) }.joinToString("").contains(q.map { base(it) }.joinToString(""))
    }
}
