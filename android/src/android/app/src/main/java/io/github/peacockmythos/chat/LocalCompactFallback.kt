package io.github.peacockmythos.chat

import com.openminis.app.data.model.LLMMessage

/**
 * Peacock Mythos: deterministic local compaction fallback.
 *
 * Model summarisation can fail for reasons unrelated to the conversation
 * (provider overflow, quota, outage). Compaction must still succeed so a
 * long session keeps working instead of repeating "Compaction failed" on
 * every turn. This builds a bounded, structured checkpoint from the
 * messages themselves: previous summary, user requests, decisions and
 * identifiers are kept (each excerpted around what matters, never blind
 * head-truncation that drops the decision at the end of a long message);
 * the original messages stay in the database untouched. Less fluent
 * than a model summary, but always available and verifiable.
 *
 * Budget: sections are built with their own caps and the tail (most
 * recent messages) is reserved first, so the final size cap can never
 * silently cut the newest context — the failure mode of a plain
 * `take(MAX_CHARS)` over the whole document.
 */
object LocalCompactFallback {
    const val MAX_CHARS = 6_000
    private const val LINE_CHARS = 280
    private val IDENTIFIER = Regex(
        """(https?://\S+|[\w.+-]+@[\w-]+\.[\w.]+|(?:[A-Za-z]:\\|/)[\w./\\-]+|\b[\w-]+\.(?:kt|py|js|ts|tsx|json|md|apk|html|css|gradle|kts|xml|zip|pdf|docx|xlsx|pptx)\b|#\d+|\bv\d+\.\d+\.\d+\b)""",
    )
    private val DECISION = Regex(
        """(?i)(قرر|اتفق|لازم|ممنوع|لا |مش عايز|عاوز|أيوة|تمام|وافق|decided|must|never|always|approved|rejected)""",
    )

    fun summarize(
        messages: List<LLMMessage>,
        previousSummary: String?,
        activeTask: String?,
    ): String {
        val header = "ملخص محلي تلقائي للمحادثة (أُنشئ دون نموذج لأن التلخيص بالنموذج لم ينجح؛ الرسائل الأصلية محفوظة)."

        // Most recent messages, reserved before anything else.
        val tail = messages.takeLast(4)
            .map { "${it.role.name.lowercase()}: ${excerpt(clean(it.content), LINE_CHARS)}" }
            .filter { it.length > 8 }
        val tailSection = if (tail.isEmpty()) "" else
            "\n\n## آخر الرسائل قبل الضغط\n" + tail.joinToString("\n") { "- $it" }

        val sections = mutableListOf<String>()

        previousSummary?.trim()?.takeIf { it.isNotEmpty() }?.let {
            // Keep the head (goal) and the tail (latest state) of a long
            // previous summary instead of only its first 2,000 chars.
            sections += "\n\n## الملخص السابق\n" + excerpt(it, 1_600)
        }
        activeTask?.trim()?.takeIf { it.isNotEmpty() }?.let {
            sections += "\n\n## المهمة الحالية\n" + excerpt(clean(it), LINE_CHARS)
        }

        val userLines = messages
            .filter { it.role == LLMMessage.Role.USER }
            .map { clean(it.content) }
            .filter { it.isNotEmpty() }
        if (userLines.isNotEmpty()) {
            // First request sets the goal; recent ones carry current intent.
            val picked = (userLines.take(3) + userLines.takeLast(12)).distinct()
            sections += "\n\n## طلبات المستخدم\n" +
                picked.joinToString("\n") { "- ${excerpt(it, LINE_CHARS)}" }
        }

        // Decisions: excerpt around the decision word itself, so a
        // decision buried at the end of a long message survives.
        val decisions = messages
            .map { clean(it.content) }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                DECISION.find(line)?.let { m -> excerptAround(line, m.range.first, LINE_CHARS) }
            }
            .distinct()
            .takeLast(10)
        if (decisions.isNotEmpty()) {
            sections += "\n\n## قرارات وقيود مذكورة\n" +
                decisions.joinToString("\n") { "- $it" }
        }

        // Identifiers: most recent first when capping (the newest file /
        // version / link is the one the next turn needs), then back to
        // chronological order for reading.
        val identifiers = messages
            .flatMap { IDENTIFIER.findAll(it.content).map { m -> m.value } }
            .distinct()
            .takeLast(40)
        if (identifiers.isNotEmpty()) {
            sections += "\n\n## مراجع ومعرفات\n" +
                identifiers.joinToString("\n") { "- $it" }
        }

        // Assemble within budget, dropping whole lines from the oldest
        // sections first; header and tail always survive.
        val budget = MAX_CHARS - header.length - tailSection.length
        val body = StringBuilder()
        for (section in sections) {
            if (body.length + section.length <= budget) {
                body.append(section)
            } else {
                val room = budget - body.length
                if (room > 80) body.append(section.take(room).substringBeforeLast('\n'))
                break
            }
        }
        return (header + body.toString() + tailSection).trim().take(MAX_CHARS)
    }

    /** Head+tail excerpt with an explicit elision marker. */
    internal fun excerpt(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val head = maxChars * 2 / 3
        val tail = maxChars - head - 3
        return text.take(head).trimEnd() + " … " + text.takeLast(tail).trimStart()
    }

    /** Excerpt centred on [index] (the decision word), elision-marked. */
    internal fun excerptAround(text: String, index: Int, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val start = (index - maxChars / 3).coerceIn(0, text.length - maxChars)
        val slice = text.substring(start, start + maxChars)
        return (if (start > 0) "… " else "") + slice.trim() +
            (if (start + maxChars < text.length) " …" else "")
    }

    private fun clean(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()
}
