package io.github.peacockmythos.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Peacock Mythos: living chat background. The glowing peacock is a planet
 * turning slowly in space, with twinkling stars and distant planets.
 * Everything sits at low alpha behind the messages, the star field is
 * drawn once per frame on one Canvas, and the clock is capped near
 * 30 fps, so reading and scrolling stay smooth.
 */
@Composable
fun PeacockSpaceBackground(modifier: Modifier = Modifier) {
    var angle by remember { mutableFloatStateOf(0f) }
    var tick by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            val dt = (now - last).coerceIn(0L, 100L) / 1000f
            if (dt >= 0.033f) { // about 30 fps is plenty for a backdrop
                last = now
                angle = (angle + 4f * dt) % 360f // one slow turn in 90 s
                tick += dt
            }
        }
    }
    val stars = remember {
        val rnd = Random(42)
        List(90) {
            floatArrayOf(
                rnd.nextFloat(), rnd.nextFloat(),
                0.6f + rnd.nextFloat() * 1.7f, rnd.nextFloat() * 6.28f,
            )
        }
    }
    val planets = remember {
        listOf(
            floatArrayOf(0.14f, 0.16f, 13f), floatArrayOf(0.86f, 0.24f, 9f),
            floatArrayOf(0.78f, 0.72f, 16f), floatArrayOf(0.10f, 0.80f, 8f),
            floatArrayOf(0.62f, 0.08f, 6f),
        )
    }
    val planetColors = listOf(
        Color(0xFF38BDF8), Color(0xFFC084FC), Color(0xFF2DD4BF),
        Color(0xFFFBBF24), Color(0xFF818CF8),
    )
    Box(modifier = modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            // Deep-space wash, darker at the edges for readability.
            drawRect(
                Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF0B1E3A).copy(alpha = 0.55f),
                        Color(0xFF050914).copy(alpha = 0.75f),
                    ),
                    center = Offset(size.width * 0.5f, size.height * 0.38f),
                    radius = size.maxDimension * 0.75f,
                ),
            )
            // Twinkling stars.
            for (s in stars) {
                val tw = 0.35f + 0.65f *
                    (0.5f + 0.5f * sin(tick * 1.6f + s[3]))
                drawCircle(
                    Color.White.copy(alpha = 0.55f * tw),
                    radius = s[2],
                    center = Offset(s[0] * size.width, s[1] * size.height),
                )
            }
            // Distant planets with a soft glow and a lit side.
            planets.forEachIndexed { i, p ->
                val c = Offset(p[0] * size.width, p[1] * size.height)
                val drift = sin(tick * 0.15f + i * 1.7f) * 3f
                val center = Offset(c.x, c.y + drift)
                drawCircle(
                    Brush.radialGradient(
                        listOf(
                            planetColors[i].copy(alpha = 0.35f),
                            Color.Transparent,
                        ),
                        center = center, radius = p[2] * 3.2f,
                    ),
                    radius = p[2] * 3.2f, center = center,
                )
                drawCircle(
                    Brush.radialGradient(
                        listOf(
                            planetColors[i].copy(alpha = 0.85f),
                            planetColors[i].copy(alpha = 0.25f),
                        ),
                        center = Offset(center.x - p[2] * 0.4f,
                            center.y - p[2] * 0.4f),
                        radius = p[2] * 1.6f,
                    ),
                    radius = p[2], center = center,
                )
            }
            // Glow halo behind the peacock planet.
            val pc = Offset(size.width * 0.5f, size.height * 0.38f)
            val pr = size.minDimension * 0.30f
            drawCircle(
                Brush.radialGradient(
                    listOf(
                        Color(0xFF22D3EE).copy(alpha = 0.30f),
                        Color(0xFF818CF8).copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
                    center = pc, radius = pr * 1.9f,
                ),
                radius = pr * 1.9f, center = pc,
            )
            // Tilted orbit ring with feather-eye lights turning on it.
            val ringW = pr * 2.9f
            val ringH = pr * 0.95f
            drawOval(
                color = Color(0xFF67E8F9).copy(alpha = 0.28f),
                topLeft = Offset(pc.x - ringW / 2, pc.y - ringH / 2),
                size = Size(ringW, ringH),
                style = Stroke(width = 2f),
            )
            for (i in 0 until 12) {
                val a = Math.toRadians((angle * 3f + i * 30f).toDouble())
                val pos = Offset(
                    pc.x + (ringW / 2 * cos(a)).toFloat(),
                    pc.y + (ringH / 2 * sin(a)).toFloat(),
                )
                drawCircle(
                    planetColors[i % planetColors.size].copy(alpha = 0.8f),
                    radius = 4.5f, center = pos,
                )
                drawCircle(Color.White.copy(alpha = 0.9f),
                    radius = 1.8f, center = pos)
            }
        }
        // The peacock planet itself, turning slowly, kept faint so text
        // above it stays easy to read.
        Image(
            painter = painterResource(R.drawable.peacock_mythos_avatar),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .graphicsLayer {
                    translationY = size.height * 0.10f
                    rotationZ = angle
                    alpha = 0.34f
                }
                .size(300.dp)
                .clip(CircleShape),
        )
    }
}
