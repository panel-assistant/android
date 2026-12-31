package io.panelassistant.android.util

/** Release version comparison for the panel app and the Companion's version picker and safety cap. */
object UpdateChecker {
    /** HA Companion version names carry a variant suffix that is not a prerelease marker. */
    internal fun stripVariant(v: String): String = Regex("-(?:full|minimal|wear)$").replace(v.trim(), "")

    private data class ParsedVersion(val numeric: List<Int>, val suffix: String)

    private fun parseVersion(value: String): ParsedVersion? {
        val normalized = value.trim().removePrefix("v")
        val base = normalized.substringBefore('-')
        if (base.isEmpty()) return null
        val numeric = base.split('.').map { it.toIntOrNull() ?: return null }
        return ParsedVersion(numeric, normalized.substringAfter('-', ""))
    }

    /** Keep Companion release selection and installer decisions on the vendor's final-counter order. */
    internal fun compareCompanionVersions(candidate: String, current: String): Int? =
        compareDottedVersions(candidate, current) { left, right ->
            comparePrerelease(left.lowercase(), right.lowercase())
        }

    /** Compare prerelease identifiers by SemVer after expanding compact release labels such as rc2. */
    internal fun compareVersions(candidate: String, current: String): Int? {
        return compareDottedVersions(
            withoutBuildMetadata(candidate) ?: return null,
            withoutBuildMetadata(current) ?: return null,
            ::compareSemVerPrerelease,
        )
    }

    private val identifiers = Regex("[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*")
    private val compactStage = Regex("(alpha|beta|preview|rc)([0-9]+)")

    private fun withoutBuildMetadata(version: String): String? {
        val value = version.trim()
        val release = value.substringBefore('+')
        if ('+' in value && !identifiers.matches(value.substringAfter('+'))) return null
        if ('-' in release && !identifiers.matches(release.substringAfter('-'))) return null
        return release
    }

    private fun compareDottedVersions(
        candidate: String,
        current: String,
        compareSuffix: (String, String) -> Int,
    ): Int? {
        val left = parseVersion(candidate) ?: return null
        val right = parseVersion(current) ?: return null
        for (i in 0 until maxOf(left.numeric.size, right.numeric.size)) {
            val compared = left.numeric.getOrElse(i) { 0 }.compareTo(right.numeric.getOrElse(i) { 0 })
            if (compared != 0) return compared
        }
        if (left.suffix == right.suffix) return 0
        if (left.suffix.isEmpty()) return 1
        if (right.suffix.isEmpty()) return -1
        return compareSuffix(left.suffix, right.suffix)
    }

    private fun compareSemVerPrerelease(left: String, right: String): Int {
        fun identifiers(value: String): List<String> {
            val parts = value.split('.')
            val stage = compactStage.matchEntire(parts.first()) ?: return parts
            return stage.destructured.toList() + parts.drop(1)
        }

        val a = identifiers(left)
        val b = identifiers(right)
        for ((index, identifier) in a.withIndex()) {
            val other = b.getOrNull(index) ?: return 1
            val aNumeric = identifier.all { it in '0'..'9' }
            val bNumeric = other.all { it in '0'..'9' }
            val order = when {
                aNumeric && bNumeric -> {
                    val x = identifier.trimStart('0')
                    val y = other.trimStart('0')
                    x.length.compareTo(y.length).takeIf { it != 0 } ?: x.compareTo(y)
                }
                aNumeric != bNumeric -> bNumeric.compareTo(aNumeric)
                else -> identifier.compareTo(other)
            }
            if (order != 0) return order
        }
        return a.size.compareTo(b.size)
    }

    private fun comparePrerelease(left: String, right: String): Int {
        fun parts(value: String): Pair<String, Int> {
            val label = Regex("[a-z]+").find(value)?.value.orEmpty()
            val number = Regex("\\d+").findAll(value).lastOrNull()?.value?.toIntOrNull() ?: 0
            return label to number
        }
        fun rank(label: String): Int = when (label) {
            "alpha" -> 0
            "beta" -> 1
            "rc" -> 2
            else -> -1
        }
        val (leftLabel, leftNumber) = parts(left)
        val (rightLabel, rightNumber) = parts(right)
        if (leftLabel != rightLabel) {
            val leftRank = rank(leftLabel)
            val rightRank = rank(rightLabel)
            if (leftRank != rightRank) return leftRank.compareTo(rightRank)
            return leftLabel.compareTo(rightLabel)
        }
        return leftNumber.compareTo(rightNumber)
    }

    internal fun isNewer(candidate: String, current: String): Boolean = compareVersions(candidate, current)?.let { it > 0 } == true
}
