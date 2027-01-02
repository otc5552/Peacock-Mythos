package io.github.peacockmythos.chat

import com.openminis.app.data.model.AgentToolDefinition
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolContractTest {
    private fun tool(name: String) =
        AgentToolDefinition(name, "d", emptyMap())

    @Test
    fun `contract names only registered tools and bans absent sandbox tools`() {
        val prompt = ToolContract.prompt(
            listOf(tool("laptop_shell"), tool("browser_use"), tool("memory_get")),
        )
        assertTrue(prompt.contains("laptop_shell, browser_use, memory_get"))
        assertTrue(prompt.contains("Not available in this build"))
        assertTrue(prompt.contains("shell_execute"))
        assertTrue(prompt.contains("Never print an invocation as text"))
        assertTrue(prompt.contains("call laptop_shell"))
    }

    @Test
    fun `empty registry forbids imitated execution`() {
        val prompt = ToolContract.prompt(emptyList())
        assertTrue(prompt.contains("no tools are registered"))
        assertTrue(prompt.contains("never claim an action was performed"))
        assertFalse(prompt.contains("Registered tools"))
    }

    @Test
    fun `textual shell_execute converts to registered laptop_shell`() {
        val tools = listOf(
            AgentToolDefinition("laptop_shell", "d", emptyMap(), required = listOf("command", "tool_title")),
        )
        val call = ToolContract.parseTextualCall(
            "shell_execute({\"command\": \"curl https://api.github.com\"})", tools,
        )
        assertEquals("laptop_shell", call!!.first)
        assertEquals("curl https://api.github.com", call.second.getString("command"))
        assertTrue(call.second.has("tool_title"))
    }

    @Test
    fun `prose mentioning a tool is not converted`() {
        val tools = listOf(tool("laptop_shell"))
        assertNull(ToolContract.parseTextualCall(
            "Use laptop_shell({\"command\": \"ls\"}) for that.", tools,
        ))
        assertNull(ToolContract.parseTextualCall(
            "{\"name\": \"shell_execute\", \"arguments\": {\"command\": \"ls\"}}",
            listOf(tool("browser_use")),
        ))
    }
}
