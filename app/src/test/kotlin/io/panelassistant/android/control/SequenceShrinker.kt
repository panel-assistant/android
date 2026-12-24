package io.panelassistant.android.control

/**
 * The shortest and plainest form of [steps] for which [stillFails] holds: runs of steps are dropped, longest first,
 * then single steps, then each step is replaced by the plainest form [simpler] offers, until nothing more helps.
 * [stillFails] must hold for [steps] and should compare the broken rule, so shrinking cannot drift to another fault.
 */
internal fun <S> shortest(steps: List<S>, simpler: (S) -> List<S> = { emptyList() }, stillFails: (List<S>) -> Boolean): List<S> {
    var best = steps
    do {
        val before = best
        var size = maxOf(best.size / 2, 1)
        while (size >= 1) {
            var from = 0
            while (from < best.size) {
                val without = best.filterIndexed { index, _ -> index !in from until from + size }
                if (stillFails(without)) best = without else from += size
            }
            size /= 2
        }
        for (index in best.indices) {
            val plainer = simpler(best[index]).firstNotNullOfOrNull { form ->
                best.toMutableList().also { it[index] = form }.takeIf(stillFails)
            }
            if (plainer != null) best = plainer
        }
    } while (best != before)
    return best
}

/** How many sequences to run: [usual], or what the environment variable `SEQUENCES` says. */
internal fun sequenceCount(usual: Int): Int = System.getenv("SEQUENCES")?.toInt() ?: usual
