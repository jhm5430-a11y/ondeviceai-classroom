package com.example.ondeviceai_teacher_v2

/** Agreement of two actual audio crops, never agreement with a reference transcript.
 * Stability is evidence for an automatic draft, not a correctness probability.
 */
object RevisionTextEvidence {
    private fun compact(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
        .filter { it.isLetterOrDigit() }

    fun plausible(text: String, durationMs: Long): Boolean {
        val value = compact(text)
        if (durationMs < 500 || value.length < 2 || value.length > 35.0 * durationMs / 1000) return false
        // Reject repeated phrases observed in silent/noisy recognition output.
        for (width in 2..minOf(16, value.length / 4)) {
            for (start in 0..value.length - width * 4) {
                val phrase = value.substring(start, start + width)
                if ((1..3).all { value.regionMatches(start + width * it, phrase, 0, width) }) return false
            }
        }
        return true
    }

    fun stable(core: String, context: String, durationMs: Long): Boolean {
        if (!plausible(core, durationMs) || !plausible(context, durationMs + 360)) return false
        val a = compact(core); val b = compact(context)
        if (a.length < 4 || b.length < 4) return false
        // A context crop must not introduce a different quantity or negation.
        if (Regex("[0-9]+").findAll(a).map { it.value }.toList() != Regex("[0-9]+").findAll(b).map { it.value }.toList()) return false
        val polarity = Regex("없|않|아니|못")
        if (polarity.findAll(a).map { it.value }.toList() != polarity.findAll(b).map { it.value }.toList()) return false
        val limit = (maxOf(a.length, b.length) * .15).toInt()
        if (kotlin.math.abs(a.length - b.length) > limit) return false
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1); current[0] = i + 1
            for (j in b.indices) current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1,
                previous[j] + if (a[i] == b[j]) 0 else 1)
            previous = current
        }
        return previous[b.length] <= limit
    }
}
