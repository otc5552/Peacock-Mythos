package io.github.peacockmythos.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.ui.chat.ChatViewModel

/**
 * Tappable reply options, like Muse's option buttons: when the assistant
 * ends a message with a bounded choice it appends one marker line
 * `[[options: first | second]]` (the bridge prompt teaches it), the
 * marker is stripped from the rendered text, and the choices appear as
 * buttons above the composer. Tapping one sends it as the user's reply.
 */
object ReplyOptions {
    val MARKER = Regex("""\[\[options:\s*(.+?)\]\]""", RegexOption.DOT_MATCHES_ALL)

    fun parse(content: String): List<String> {
        val match = MARKER.findAll(content).lastOrNull() ?: return emptyList()
        return match.groupValues[1]
            .split('|')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 120 }
            .distinct()
            .take(4)
            .takeIf { it.size >= 2 }
            ?: emptyList()
    }

    fun strip(content: String): String =
        io.github.peacockmythos.PeacockUiLogic.sanitizeUiText(
            content.replace(MARKER, ""),
        )
}

@Composable
fun ReplyOptionsHost(viewModel: ChatViewModel) {
    val messages by viewModel.uiMessages.collectAsState()
    val last = messages.lastOrNull { it.role == "assistant" && !it.isStreaming }
        ?: return
    // Only the newest assistant turn offers options, and only until the
    // user answers it.
    if (messages.lastOrNull()?.id != last.id) return
    val options = remember(last.id, last.content) { ReplyOptions.parse(last.content) }
    if (options.isEmpty()) return
    var answeredFor by remember { mutableStateOf<String?>(null) }
    if (answeredFor == last.id) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            OutlinedButton(
                onClick = {
                    answeredFor = last.id
                    viewModel.sendMessage(option)
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    option,
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
