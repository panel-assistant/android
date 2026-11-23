package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaPaneldV2Protocol

/**
 * The collector's unchanged wrapper, validated before any membership reaches the native owner.
 * This fixed schema has no recursive values. Its small reader also rejects the lenient syntax and
 * duplicate keys accepted by Android's JSONObject, without changing or reserializing the callback.
 */
internal object PanelAssistantFilterCallback {
    data class Batch(val accessed: Map<String, Long>, val missing: List<String>)

    fun parse(raw: String): Batch? {
        // Match the actual bridge's UTF16 ceiling, before allocating any parsed member collections.
        if (raw.length > HaPaneldV2Protocol.MAX_MESSAGE_CHARS) return null
        return try { Reader(raw).read() } catch (_: IllegalArgumentException) { null }
    }

    private class Reader(private val raw: String) {
        private var at = 0
        private val accessed = linkedMapOf<String, Long>()
        private val missing = linkedSetOf<String>()

        fun read(): Batch {
            fields(setOf("type", "payload")) { key ->
                when (key) {
                    "type" -> require(string() == "entityLearningAccesses")
                    "payload" -> fields(setOf("accessed", "missing")) { field ->
                        when (field) {
                            "accessed" -> reads()
                            "missing" -> misses()
                        }
                    }
                }
            }
            whitespace()
            require(at == raw.length)
            return Batch(accessed, missing.toList())
        }

        private fun fields(expected: Set<String>, value: (String) -> Unit) {
            expect('{')
            val seen = mutableSetOf<String>()
            do {
                val key = string()
                require(key in expected && seen.add(key))
                expect(':'); value(key)
            } while (take(','))
            expect('}')
            require(seen == expected)
        }

        private fun reads() {
            expect('{')
            if (take('}')) return
            do {
                require(accessed.size < MAX_IDS)
                val id = string()
                require(validId(id) && id !in accessed)
                expect(':')
                whitespace()
                val start = at
                require(peek() in '1'..'9')
                while (peek() in '0'..'9') at++
                val count = raw.substring(start, at).toLongOrNull()
                require(count != null && count in 1..MAX_COUNT)
                accessed[id] = count
            } while (take(','))
            expect('}')
        }

        private fun misses() {
            expect('[')
            if (take(']')) return
            do {
                require(missing.size < MAX_IDS)
                val id = string()
                require(validId(id) && missing.add(id))
            } while (take(','))
            expect(']')
        }

        private fun string(): String {
            expect('"')
            val result = StringBuilder()
            while (true) {
                require(at < raw.length)
                when (val char = raw[at++]) {
                    '"' -> return result.toString()
                    '\\' -> {
                        require(at < raw.length)
                        result.append(when (val escaped = raw[at++]) {
                            '"', '\\', '/' -> escaped
                            'b' -> '\b'
                            'f' -> '\u000c'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'u' -> {
                                require(at + 4 <= raw.length)
                                val hex = raw.substring(at, at + 4)
                                require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                                at += 4
                                hex.toInt(16).toChar()
                            }
                            else -> throw IllegalArgumentException("Invalid callback escape")
                        })
                    }
                    else -> { require(char >= ' '); result.append(char) }
                }
                // All schema strings and entity ids fit this decoded bound, including escaped ids.
                require(result.length <= 255)
            }
        }

        private fun whitespace() { while (peek() in " \t\r\n") at++ }
        private fun peek(): Char = raw.getOrNull(at) ?: '\u0000'
        private fun take(char: Char): Boolean {
            whitespace()
            return (peek() == char).also { if (it) at++ }
        }
        private fun expect(char: Char) { require(take(char)) }
    }

    private fun validId(id: String): Boolean = id.length in 1..255 && ENTITY.matches(id)
    private const val MAX_IDS = 1024
    private const val MAX_COUNT = 50_000_000L
    private val ENTITY = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")
}
