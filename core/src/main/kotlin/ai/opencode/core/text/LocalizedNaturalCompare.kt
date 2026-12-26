package ai.opencode.core.text

import java.text.Collator
import java.util.Locale

/**
 * Which algorithm [compareLocalizedNatural] uses. Both modes exist on purpose: the drawer and
 * settings server menus order names by whole text runs ([Chunks]), while `:server`'s directory
 * listing and capability names compare single characters ([Characters]). The two differ
 * observably (under SECONDARY, "á" vs "Ab" is -1 by chunks and +1 by characters), so picking one
 * would change a visible order; kept until a product decision says otherwise.
 */
enum class NaturalCompareMode {
    /** Runs of digits compare by value; each text run compares whole through the collator. */
    Chunks,

    /** Single characters compare through the collator; digit runs compare by value. */
    Characters,
}

/**
 * Natural name comparison: digit runs compare by value (leading zeros ignored) and text compares
 * through a locale collator at [strength] in [mode]. Short strings created per comparison are
 * fine; callers sorting many names should pass a hoisted [Collator] to the other overload.
 */
fun compareLocalizedNatural(
    a: String,
    b: String,
    strength: Int = Collator.SECONDARY,
    mode: NaturalCompareMode = NaturalCompareMode.Chunks,
    locale: Locale = Locale.getDefault(),
): Int = compareLocalizedNatural(a, b, Collator.getInstance(locale).apply { this.strength = strength }, mode)

/** [compareLocalizedNatural] with a ready [collator] (its strength is the one it uses). */
fun compareLocalizedNatural(a: String, b: String, collator: Collator, mode: NaturalCompareMode): Int = when (mode) {
    NaturalCompareMode.Chunks -> compareChunks(a, b, collator)
    NaturalCompareMode.Characters -> compareCharacters(a, b, collator)
}

private fun compareChunks(a: String, b: String, collator: Collator): Int {
    val left = chunks(a)
    val right = chunks(b)
    for (i in 0 until minOf(left.size, right.size)) {
        val x = left[i]
        val y = right[i]
        val result = if (x[0].isDigit() && y[0].isDigit()) {
            val tx = x.trimStart('0')
            val ty = y.trimStart('0')
            tx.length.compareTo(ty.length).takeIf { it != 0 } ?: tx.compareTo(ty)
        } else {
            collator.compare(x, y)
        }
        if (result != 0) return result
    }
    return left.size.compareTo(right.size)
}

private fun chunks(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val out = ArrayList<String>()
    var start = 0
    for (i in 1..text.length) {
        if (i == text.length || text[i].isDigit() != text[start].isDigit()) {
            out += text.substring(start, i)
            start = i
        }
    }
    return out
}

private fun compareCharacters(a: String, b: String, collator: Collator): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            val startA = i
            val startB = j
            while (i < a.length && a[i].isDigit()) i++
            while (j < b.length && b[j].isDigit()) j++
            val numberA = a.substring(startA, i).trimStart('0')
            val numberB = b.substring(startB, j).trimStart('0')
            if (numberA.length != numberB.length) return numberA.length - numberB.length
            val compared = numberA.compareTo(numberB)
            if (compared != 0) return compared
        } else {
            val compared = collator.compare(ca.toString(), cb.toString())
            if (compared != 0) return compared
            i++
            j++
        }
    }
    return (a.length - i) - (b.length - j)
}
