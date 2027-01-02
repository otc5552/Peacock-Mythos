package io.github.peacockmythos.chat

import com.openminis.app.data.model.AgentToolDefinition
import org.json.JSONObject

/**
 * The tool contract for one turn, generated from the definitions actually
 * sent with the request.
 *
 * The upstream system prompt describes a Linux sandbox (shell_execute,
 * file_read, android-* CLIs) that this build does not bundle, so those
 * tools are absent from the request while the prompt still teaches them.
 * A model that follows the prompt then prints an invocation as text
 * ("shell_execute" plus a curl command in chat) instead of calling a real
 * tool. This contract is appended after that prompt and states the exact
 * registered set, so prompt and registry cannot disagree.
 */
object ToolContract {

    fun prompt(tools: List<AgentToolDefinition>): String {
        val names = tools.map { it.name }.distinct()
        if (names.isEmpty()) {
            return "Tool contract for this turn: no tools are registered. " +
                "Answer in text only. Never print a tool invocation, a shell " +
                "command presented as execution, or JSON that imitates a " +
                "tool call, and never claim an action was performed."
        }
        val unavailable = listOf(
            "shell_execute", "file_read", "file_write", "file_edit",
        ).filter { it !in names }
        return buildString {
            append("Tool contract for this turn (this overrides any earlier ")
            append("tool description that disagrees):\n")
            append("- Registered tools, the only ones you may call: ")
            append(names.joinToString(", ")).append(".\n")
            if (unavailable.isNotEmpty()) {
                append("- Not available in this build, never call or imitate: ")
                append(unavailable.joinToString(", ")).append(".\n")
            }
            if ("laptop_shell" in names) {
                append("- For shell work, git, curl and developer tools, call ")
                append("laptop_shell. For web pages and GitHub search, call ")
                append("browser_use or laptop_browser.\n")
            } else if ("browser_use" in names) {
                append("- For web pages and GitHub search, call browser_use.\n")
            }
            append("- Invoke tools only through the structured function-calling ")
            append("mechanism. Never print an invocation as text, code, or JSON ")
            append("in your reply; printed invocations are not executed.\n")
            append("- After a tool result returns, continue from that result. ")
            append("Never claim success for an action no tool result proves.")
        }
    }

    /**
     * Strict whole-reply textual invocation -> structured call, or null.
     * Only a reply that is entirely one invocation converts; prose that
     * merely mentions a tool stays prose. The name must be registered
     * (shell_execute maps to laptop_shell when that is registered).
     */
    fun parseTextualCall(
        text: String,
        tools: List<AgentToolDefinition>,
    ): Pair<String, JSONObject>? {
        val names = tools.map { it.name }.toSet()
        if (names.isEmpty()) return null
        var body = text.trim()
        if (body.startsWith("<tool_call>") && body.endsWith("</tool_call>")) {
            body = body.removePrefix("<tool_call>").removeSuffix("</tool_call>").trim()
        } else if (body.startsWith("```") && body.endsWith("```")) {
            body = body.removePrefix("```").removeSuffix("```").trim()
            if (body.startsWith("json")) body = body.removePrefix("json").trim()
        }
        fun resolve(rawName: String, args: JSONObject): Pair<String, JSONObject>? {
            val name = when {
                rawName in names -> rawName
                rawName == "shell_execute" && "laptop_shell" in names -> "laptop_shell"
                else -> return null
            }
            val def = tools.first { it.name == name }
            if ("tool_title" in def.required && !args.has("tool_title")) {
                args.put("tool_title", "تنفيذ أداة")
            }
            return name to args
        }
        // name({ ... })
        val callMatch = Regex("""^([A-Za-z_][A-Za-z0-9_]*)\s*\((\{.*\})\)$""", RegexOption.DOT_MATCHES_ALL)
            .matchEntire(body)
        if (callMatch != null) {
            val args = try { JSONObject(callMatch.groupValues[2]) } catch (_: Exception) { return null }
            return resolve(callMatch.groupValues[1], args)
        }
        val obj = try { JSONObject(body) } catch (_: Exception) { return null }
        val rawName = obj.optString("name", "").ifEmpty { obj.optString("tool", "") }
        if (rawName.isEmpty()) return null
        val rawArgs = obj.opt("arguments") ?: obj.opt("parameters") ?: obj.opt("input")
        val args = when (rawArgs) {
            is JSONObject -> rawArgs
            is String -> try { JSONObject(rawArgs) } catch (_: Exception) { return null }
            null -> JSONObject()
            else -> return null
        }
        return resolve(rawName, args)
    }
}
