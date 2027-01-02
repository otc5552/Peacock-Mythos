package io.github.peacockmythos.ui.avatar

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * Peacock Mythos: the owner's glowing peacock in the centre of the chat
 * header, its feather eyes turning in a circle around it. The picture
 * itself never rotates or distorts; only the feather ring drawn from its
 * own colours (teal, blue, violet, gold) orbits it. The ring turns slowly
 * at rest and clearly faster while real work is running, so the motion
 * says what the agent is doing. Size comes from Settings, Appearance,
 * Avatar size, as before.
 */
@Composable
fun PeacockAvatar(
    mood: AgentMood,
    size: Dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onClick: (() -> Unit)? = null,
) {
    // Degrees per second: calm at rest, busy while working.
    val speed = when (mood) {
        AgentMood.WORKING -> 90f
        AgentMood.WAITING -> 42f
        AgentMood.HAPPY -> 64f
        AgentMood.ERROR -> 12f
        AgentMood.IDLE -> 18f
    }
    var angle by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(speed) {
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            val dt = (now - last).coerceIn(0L, 100L) / 1000f
            last = now
            angle = (angle + speed * dt) % 360f
        }
    }

    val ringColors = listOf(
        Color(0xFF2DD4BF), // teal
        Color(0xFF38BDF8), // sky blue
        Color(0xFF818CF8), // indigo
        Color(0xFFC084FC), // violet
    )

    Box(
        modifier = modifier
            .size(size)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        // The peacock itself, exact picture, gently inset so the ring has room.
        Image(
            painter = painterResource(R.drawable.peacock_mythos_avatar),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .padding(size * 0.09f)
                .clip(CircleShape),
        )
        // Feather eyes orbiting in a circle around it.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(this.size.width / 2f, this.size.height / 2f)
            val orbit = this.size.minDimension / 2f * 0.93f
            val featherW = this.size.minDimension * 0.085f
            val featherH = this.size.minDimension * 0.13f
            // Faint orbit line the feathers travel on.
            drawCircle(
                color = Color(0xFF38BDF8).copy(alpha = 0.25f),
                radius = orbit,
                center = center,
                style = Stroke(width = this.size.minDimension * 0.012f),
            )
            val count = 12
            for (i in 0 until count) {
                val a = Math.toRadians((angle + i * 360f / count).toDouble())
                val pos = Offset(
                    center.x + orbit * cos(a).toFloat(),
                    center.y + orbit * sin(a).toFloat(),
                )
                val color = ringColors[i % ringColors.size]
                // Each feather eye points outward as it travels.
                rotate(degrees = angle + i * 360f / count + 90f, pivot = pos) {
                    drawOval(
                        color = color.copy(alpha = 0.9f),
                        topLeft = Offset(pos.x - featherW / 2f, pos.y - featherH / 2f),
                        size = Size(featherW, featherH),
                    )
                    drawOval(
                        color = Color(0xFF1E3A8A),
                        topLeft = Offset(pos.x - featherW * 0.3f, pos.y - featherH * 0.32f),
                        size = Size(featherW * 0.6f, featherH * 0.64f),
                    )
                    drawCircle(
                        color = Color(0xFFF59E0B),
                        radius = featherW * 0.16f,
                        center = pos,
                    )
                }
            }
        }
    }
}
