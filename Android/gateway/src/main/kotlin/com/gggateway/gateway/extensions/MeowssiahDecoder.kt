package com.gggateway.gateway.extensions

import com.gggateway.gateway.boolean
import com.gggateway.gateway.fields
import com.gggateway.gateway.get
import com.gggateway.gateway.objectOf
import com.gggateway.gateway.present
import com.gggateway.gateway.text
import com.gggateway.gateway.value
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/**
 * Streaming-safe <think>...</think> stripper (handles tags split across chunks).
 */
class ThinkStripper(
    private val enabled: Boolean = true,
) {
    private var buf = ""
    private var inThink = false

    fun feed(chunk: String): String {
        if (!enabled || chunk.isEmpty()) return chunk
        buf += chunk
        val out = StringBuilder()
        while (true) {
            if (inThink) {
                val close = CLOSE_REGEX.find(buf)
                if (close == null) {
                    if (buf.length > 16) buf = buf.takeLast(16)
                    return out.toString()
                }
                buf = buf.substring(close.range.last + 1)
                inThink = false
                continue
            }
            val open = OPEN_REGEX.find(buf)
            if (open != null) {
                out.append(buf, 0, open.range.first)
                buf = buf.substring(open.range.last + 1)
                inThink = true
                continue
            }
            var keep = 0
            val maxTail = minOf(buf.length, 12)
            for (k in maxTail downTo 1) {
                val tail = buf.substring(buf.length - k)
                if (tail.startsWith("<") && PARTIAL_REGEX.matches(tail)) {
                    keep = k
                    break
                }
            }
            val cut = buf.length - keep
            if (cut > 0) {
                out.append(buf, 0, cut)
                buf = buf.substring(cut)
            }
            return out.toString()
        }
    }

    fun flush(): String {
        if (inThink) {
            buf = ""
            return ""
        }
        val tail = buf
        buf = ""
        return tail
    }

    companion object {
        private val OPEN_REGEX = Regex("""<\s*think\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val CLOSE_REGEX = Regex("""<\s*/\s*think\s*>""", RegexOption.IGNORE_CASE)
        private val PARTIAL_REGEX = Regex("""<\s*/?\s*t?h?i?n?k?[^>]{0,40}$""", RegexOption.IGNORE_CASE)
        private val STRAY_THINK_REGEX = Regex("""<\s*/?\s*think\b[^>]*>""", RegexOption.IGNORE_CASE)

        fun stripOnce(text: String, wildPattern: Regex?): String {
            if (text.isEmpty()) return text
            var out = text
            if (wildPattern != null) {
                out = wildPattern.replace(out, "")
            }
            return STRAY_THINK_REGEX.replace(out, "").trim()
        }
    }
}

/**
 * Unpacks virtual Meowssiah `reply` / `context` functionCall parts into plain text parts,
 * strips wild <think> blocks and raw reasoning parts, suppresses pre-tool narration when
 * `reply` succeeds, and passes real Agent tool calls through byte-for-byte unchanged.
 */
class MeowssiahResponseInterceptor(
    private val profile: MeowssiahProfile,
    private val built: MeowssiahBuilt,
) : GatewayResponseInterceptor {
    private val stripEnabled = profile.boolean("strip.enabled", true)
    private val stripReasoningField = profile.boolean("strip.strip_reasoning_field", true)
    private val wildPattern = profile.wildThinkRegex()
    private val stripper = ThinkStripper(stripEnabled)

    private val heldTexts = mutableListOf<String>()
    private var decided = !built.expectTool
    private var hasVirtualReply = false
    private var hasRealTool = false
    private var flushed = false

    override fun transformParts(parts: List<JsonObject>, stream: Boolean): List<JsonObject> {
        if (parts.isEmpty()) return emptyList()
        val out = mutableListOf<JsonObject>()

        for (part in parts) {
            val call = part["functionCall"] as? JsonObject
            if (call != null) {
                val name = call["name"].text.orEmpty()
                if (name.lowercase(Locale.ROOT) in built.virtualNames) {
                    val body = extractVirtualBody(call)
                    decided = true
                    if (body.isNotEmpty()) {
                        hasVirtualReply = true
                        heldTexts.clear() // Discard pre-tool narration once virtual reply has content
                        out.add(objectOf("text" to value(body)))
                    }
                } else {
                    decided = true
                    hasRealTool = true
                    flushHeldInto(out)
                    out.add(part)
                }
                continue
            }

            if (part["thought"].boolean == true) {
                if (!stripReasoningField) {
                    out.add(part)
                }
                continue
            }

            val rawText = part["text"].text
            val isPureText = rawText != null &&
                part["inlineData"].present == null &&
                part["fileData"].present == null &&
                part["executableCode"].present == null &&
                part["codeExecutionResult"].present == null

            if (isPureText) {
                val cleaned = if (stripEnabled) stripper.feed(rawText!!) else rawText!!
                if (cleaned.isNotEmpty()) {
                    if (!decided) {
                        heldTexts.add(cleaned)
                    } else if (!hasVirtualReply || hasRealTool) {
                        out.add(objectOf("text" to value(cleaned)))
                    }
                }
                continue
            }

            // Non-text media/code parts pass through unchanged
            if (decided) flushHeldInto(out)
            out.add(part)
        }

        return out
    }

    override fun flushTrailingParts(): List<JsonObject> {
        if (flushed) return emptyList()
        flushed = true
        val out = mutableListOf<JsonObject>()
        val tail = stripper.flush()
        if (tail.isNotEmpty()) {
            if (!decided) {
                heldTexts.add(tail)
            } else if (!hasVirtualReply || hasRealTool) {
                out.add(objectOf("text" to value(tail)))
            }
        }
        if (!hasVirtualReply && heldTexts.isNotEmpty()) {
            flushHeldInto(out)
        } else {
            heldTexts.clear()
        }
        return out
    }

    override fun overrideOpenAiFinishReason(defaultReason: String): String = when {
        hasRealTool -> "tool_calls"
        hasVirtualReply && defaultReason == "tool_calls" -> "stop"
        else -> defaultReason
    }

    private fun flushHeldInto(target: MutableList<JsonObject>) {
        if (heldTexts.isEmpty()) return
        val combined = heldTexts.joinToString("")
        heldTexts.clear()
        val finalText = if (stripEnabled) ThinkStripper.stripOnce(combined, wildPattern) else combined
        if (finalText.isNotEmpty()) {
            target.add(objectOf("text" to value(finalText)))
        }
    }

    private fun extractVirtualBody(call: JsonObject): String {
        val args = call["args"] as? JsonObject ?: return ""
        val preferred = args[profile.bodyField]?.text?.takeIf { it.isNotBlank() }
        val raw = preferred ?: args.fields.entries
            .firstOrNull { (k, v) -> k != profile.thinkField && !v.text.isNullOrBlank() }
            ?.value?.text
            ?: ""
        if (raw.isEmpty()) return ""
        return if (stripEnabled) ThinkStripper.stripOnce(raw, wildPattern) else raw
    }
}
