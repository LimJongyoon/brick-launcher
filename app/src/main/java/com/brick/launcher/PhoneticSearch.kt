package com.brick.launcher

/**
 * Cross-script app search by sound: "인스타" finds Instagram, "kakao" finds 카카오톡.
 *
 * Hangul is romanized (as pronounced, so 넷 → "net"), then both sides are reduced to
 * pronunciation keys that forgive the usual Korean↔English spelling gaps (b/p/f, d/t, g/k/c,
 * l/r, j/ch/z, the inserted ㅡ in 스/크/드, a silent English r before a consonant):
 *  - a consonant skeleton (Instagram → NSTKLM, 인스타 → NST), matched as a prefix of the
 *    name or of one of its words;
 *  - a vowel-aware key (카카오톡 → KAKAOTOK), matched anywhere in the name.
 */
object PhoneticSearch {

    private val INITIAL = arrayOf(
        "g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s", "ss", "", "j", "jj", "ch", "k", "t", "p", "h"
    )
    private val MEDIAL = arrayOf(
        "a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa", "wae", "oe", "yo", "u", "wo", "we",
        "wi", "yu", "eu", "ui", "i"
    )
    // Finals as pronounced (ㅅ/ㅈ/ㅊ/ㅌ/ㅎ → t, ㅋ/ㄲ → k, ㅍ → p).
    private val FINAL = arrayOf(
        "", "k", "k", "k", "n", "n", "n", "t", "l", "k", "m", "l", "l", "l", "p", "l", "m", "p", "p",
        "t", "t", "ng", "t", "t", "k", "t", "p", "t"
    )

    /** One way of pronouncing a name. */
    private class Keys(val skeleton: String, val wordSkeletons: List<String>, val vowelKey: String)

    private val cache = HashMap<String, List<Keys>>()

    /**
     * How well [query] sounds like [name], across Hangul and Latin: 0 = same sound, higher = a
     * looser prefix match, null = no match.
     */
    fun score(name: String, query: String): Int? {
        // Only across scripts: same-script search is plain substring matching already.
        val qHangul = query.any { isHangul(it) }; val qLatin = query.any { it.lowercaseChar() in 'a'..'z' }
        val nHangul = name.any { isHangul(it) }; val nLatin = name.any { it.lowercaseChar() in 'a'..'z' }
        if (!((qHangul && nLatin) || (qLatin && nHangul))) return null
        val qs = keys(query)
        val ns = synchronized(cache) { cache.getOrPut(name) { keys(name) } }
        var best: Int? = null
        for (q in qs) for (n in ns) {
            val s = when {
                q.skeleton.length >= 2 && n.skeleton.startsWith(q.skeleton) ->
                    n.skeleton.length - q.skeleton.length
                q.skeleton.length >= 2 && n.wordSkeletons.any { it.startsWith(q.skeleton) } ->
                    n.skeleton.length - q.skeleton.length + 1
                q.vowelKey.length >= 3 && n.vowelKey.contains(q.vowelKey) ->
                    n.vowelKey.length - q.vowelKey.length
                else -> null
            } ?: continue
            if (best == null || s < best) best = s
        }
        return best
    }

    private fun isHangul(c: Char) = c.code in 0xAC00..0xD7A3

    /** [apps] whose name contains [query], then those that only sound like it, closest first. */
    fun <T> filter(apps: List<T>, query: String, name: (T) -> String): List<T> {
        if (query.isBlank()) return emptyList()
        val direct = apps.filter { name(it).contains(query, ignoreCase = true) }
        val directSet = direct.toHashSet()
        val sounds = apps.mapNotNull { app ->
            if (app in directSet) null else score(name(app), query.trim())?.let { app to it }
        }.sortedBy { it.second }.map { it.first }
        return direct + sounds
    }

    /** Every plausible reading: English spellings fork on soft g (Gemini) and th (Threads → 스레드). */
    private fun keys(text: String): List<Keys> {
        val words = text.split(' ', '-', '_', '.', '(', ')', '·').filter { it.isNotBlank() }
        val readings = mutableListOf(words.map { latin(romanize(it)) })
        if (text.any { it.lowercaseChar() in 'a'..'z' }) {
            readings += words.map { latin(romanize(it), softG = true, thAsS = true) }
        }
        return readings.distinct().map { roman ->
            Keys(
                skeleton = skeleton(roman.joinToString("")),
                wordSkeletons = roman.map { skeleton(it) },
                vowelKey = vowelKey(roman.joinToString("")),
            )
        }
    }

    private fun romanize(s: String): String = buildString {
        for (ch in s) {
            val code = ch.code - 0xAC00
            if (code in 0 until 11172) {
                append(INITIAL[code / 588]); append(MEDIAL[(code % 588) / 28]); append(FINAL[code % 28])
            } else append(ch.lowercaseChar())
        }
    }

    /** Letters only, with English spellings folded to how Korean writes them. */
    private fun latin(s: String, softG: Boolean = false, thAsS: Boolean = false): String {
        var t = s.lowercase().filter { it in 'a'..'z' }
        if (softG) t = Regex("g(?=[eiy])").replace(t, "j")
        t = t.replace("tion", "sion").replace("chr", "kr").replace("ph", "f").replace("sh", "s")
            .replace("th", if (thAsS) "s" else "t")
            .replace("ck", "k").replace("x", "ks").replace("ch", "j").replace("ng", "n")
        // Non-rhotic r: "-er" is 어 (uber → 우버), any other r before a consonant or at the end
        // is silent (discord → 디스코드).
        t = Regex("er(?=[^aeiouy]|$)").replace(t, "eo")
        t = Regex("r(?=[^aeiouy]|$)").replace(t, "")
        return t
    }

    private fun consonant(c: Char): Char? = when (c) {
        'b', 'p', 'f', 'v' -> 'P'
        'd', 't' -> 'T'
        'g', 'k', 'c', 'q' -> 'K'
        'j', 'z' -> 'J'
        's' -> 'S'
        'l', 'r' -> 'L'
        'm' -> 'M'
        'n' -> 'N'
        else -> null // vowels, h, w, y
    }

    private fun skeleton(s: String): String = buildString {
        for (c in s) {
            val k = consonant(c) ?: continue
            if (isEmpty() || last() != k) append(k)
        }
    }

    private fun vowelKey(s: String): String {
        val t = s.replace("eo", "o").replace("eu", "u").replace("ae", "e").replace("oo", "u")
            .replace("ee", "i").replace("y", "i").replace("w", "u")
        return buildString {
            for (c in t) {
                val k = consonant(c) ?: when (c) {
                    'a' -> 'A'; 'e' -> 'E'; 'i' -> 'I'; 'o' -> 'O'; 'u' -> 'U'; else -> null
                } ?: continue
                if (isEmpty() || last() != k) append(k)
            }
        }
    }
}
