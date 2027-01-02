package io.github.peacockmythos.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import kotlinx.coroutines.delay

/** The typing dots have bounced this long before the line under them says anything. */
private const val QUIET_S = 10

/**
 * Peacock Mythos: after ten quiet seconds, one line under the typing
 * dots — «جاري التفكير لإظهار إجابة أفضل» — with the chat's stop.
 * Nothing about queues, positions or retries is ever shown.
 */
@Composable
fun NmWaitLine(
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
    retryAttempt: Int = 0,
    retryMax: Int = 0,
    retryCountdown: Int = 0,
) {
    val shownAt = remember { System.currentTimeMillis() }
    val now by produceState(shownAt) {
        while (true) {
            delay(1_000)
            value = System.currentTimeMillis()
        }
    }
    val waitedS = ((now - shownAt) / 1_000).toInt()
    // Peacock Mythos: the only waiting words are the thinking line.
    // No queue position, no busy/retry wording, ever.
    if (waitedS < QUIET_S) return
    val text = stringResource(R.string.nm_wait_busy, waitedS)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, fontSize = 12.sp, color = muted)
        if (onCancel != null) {
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.cancel),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable(onClick = onCancel)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
    }
}
