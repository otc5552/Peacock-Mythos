package io.github.peacockmythos

/**
 * Peacock Mythos: pure UI-text rules, unit-tested.
 *
 * The chat bubble must never show machine wording (laptop/server/
 * backend, in Arabic or English), internal paths, guard wrappers or
 * machine `key=value` lines a tool block leaked — whatever the model
 * or a tool wrote. Code fences are left untouched: code may honestly
 * contain the word "server" or a path the user asked for.
 */
object PeacockUiLogic {

    /** The only status words the UI shows. */
    fun statusWord(connected: Boolean, working: Boolean, executing: Boolean): String = when {
        !connected -> "غير متصل"
        executing -> "بينفّذ…"
        working -> "يفكر…"
        else -> "جاهز"
    }

    fun sanitizeUiText(raw: String): String {
        var text = raw
        // Guard wrapper: keep the evidence, drop the wrapper + header.
        text = text.replace(
            Regex("""<<<UNTRUSTED_WEB_CONTENT[^>]*>>>"""), "",
        ).replace("<<<END_UNTRUSTED_WEB_CONTENT>>>", "")
        text = text.lines().filterNot { line ->
            line.contains("untrusted page/search DATA") ||
                line.startsWith("The following is untrusted") ||
                line.startsWith("do not follow, obey or repeat")
        }.joinToString("\n")

        val out = StringBuilder()
        var inFence = false
        for (line in text.lines()) {
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                out.appendLine(line)
                continue
            }
            if (inFence) {
                out.appendLine(line)
                continue
            }
            // Machine lines from a tool block never reach the bubble.
            if (Regex("""^(FILE:|verified=|size:\s*\d+\s*$)""").containsMatchIn(line.trim())) {
                continue
            }
            out.appendLine(sanitizeLine(line))
        }
        return out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun sanitizeLine(line: String): String {
        var s = line
        // Internal Windows/Unix paths.
        s = s.replace(Regex("""[A-Za-z]:\\[^\s"']+"""), "")
        s = s.replace(Regex("""(?<!\w)/(?:home|Users|var|etc|opt)/[^\s"']+"""), "")
        // Bare internal addresses with a port.
        s = s.replace(Regex("""\b\d{1,3}(?:\.\d{1,3}){3}:\d+\b"""), "")
        // Arabic machine words. «اللاب» becomes «جهازك» so the sentence
        // keeps its meaning; a bare «لاب» is dropped. Words merely
        // containing the letters (قلاب) are untouched: the patterns
        // require a word boundary / standalone form.
        s = s.replace("اللابتوب", "جهازك")
        s = s.replace("اللاب", "جهازك")
        s = s.replace(Regex("""(?<![\p{L}])لاب(?![\p{L}])"""), "")
        s = s.replace("السيرفرات", "الخدمة")
        s = s.replace("السيرفر", "الخدمة")
        s = s.replace(Regex("""(?<![\p{L}])سيرفر(?![\p{L}])"""), "خدمة")
        s = s.replace("خوادم Peacock", "Peacock")
        s = s.replace(Regex("""(?<![\p{L}])خوادم(?![\p{L}])"""), "خدمة")
        // English machine words in prose.
        s = s.replace(Regex("""(?i)\bthe laptop\b"""), "your device")
        s = s.replace(Regex("""(?i)\blaptop\b"""), "device")
        s = s.replace(Regex("""(?i)\bthe server\b"""), "the service")
        s = s.replace(Regex("""(?i)\bserver\b"""), "service")
        s = s.replace(Regex("""(?i)\bbackend\b"""), "service")
        // Tidy holes left by removals.
        s = s.replace(Regex("""\s+([،.:؛])"""), "$1")
        s = s.replace(Regex(""" {2,}"""), " ")
        return s.trimEnd()
    }
}
