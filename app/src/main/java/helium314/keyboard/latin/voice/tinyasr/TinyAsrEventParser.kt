// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice.tinyasr

import org.json.JSONArray

/**
 * Stateful parser for JSON event arrays emitted by TinyASR (`tinyasr_session_push` / `tinyasr_session_finish`).
 *
 * Event format per tinyasr.h:
 * - {"type":"commit","words":[{"text":"...","start":0.1,"end":0.5,"join":true}]}
 * - {"type":"partial","open":[...],"tail":[...]}
 * - {"type":"replace","words":[...]}
 * - {"type":"eou","at":3.1,"p":0.93}
 */
class TinyAsrEventParser {
    private val committedBuilder = StringBuilder()
    var currentPartial: String = ""
        private set

    val committedText: String
        get() = committedBuilder.toString().trim()

    val previewText: String
        get() = joinSegments(committedText, currentPartial)

    val finalText: String
        get() = joinSegments(committedText, currentPartial)

    fun reset() {
        committedBuilder.setLength(0)
        currentPartial = ""
    }

    /**
     * Applies a JSON event array returned by TinyASR.
     * Returns true if visible text changed.
     */
    fun applyEvents(eventsJson: String?): Boolean {
        if (eventsJson.isNullOrBlank()) return false
        val previousPreview = previewText
        val events = try {
            JSONArray(eventsJson)
        } catch (_: Exception) {
            return false
        }

        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            when (ev.optString("type")) {
                "commit" -> {
                    val words = ev.optJSONArray("words") ?: continue
                    appendWords(committedBuilder, words)
                    // Clear partial when final words are committed; subsequent partial event updates open/tail.
                    currentPartial = ""
                }
                "replace" -> {
                    val words = ev.optJSONArray("words") ?: continue
                    committedBuilder.setLength(0)
                    appendWords(committedBuilder, words)
                    currentPartial = ""
                }
                "partial" -> {
                    val openBuf = StringBuilder()
                    ev.optJSONArray("open")?.let { appendWords(openBuf, it) }
                    ev.optJSONArray("tail")?.let { appendWords(openBuf, it) }
                    currentPartial = openBuf.toString().trim()
                }
                "eou" -> {
                    // End-of-turn signal; committed/partial updates arrive in paired events.
                }
            }
        }
        return previewText != previousPreview
    }

    companion object {
        fun appendWords(target: StringBuilder, words: JSONArray) {
            for (i in 0 until words.length()) {
                val w = words.optJSONObject(i) ?: continue
                val text = w.optString("text", "")
                if (text.isEmpty()) continue
                val join = w.optBoolean("join", false)
                if (join) {
                    target.append(text)
                } else {
                    if (target.isNotEmpty()) {
                        val last = target[target.length - 1]
                        if (!last.isWhitespace() && !text[0].isWhitespace()) {
                            target.append(' ')
                        }
                    }
                    target.append(text)
                }
            }
        }

        fun joinSegments(first: String, second: String): String {
            val a = first.trim()
            val b = second.trim()
            return when {
                a.isEmpty() -> b
                b.isEmpty() -> a
                b.startsWith("\n") -> "$a$b"
                else -> "$a $b"
            }
        }
    }
}
