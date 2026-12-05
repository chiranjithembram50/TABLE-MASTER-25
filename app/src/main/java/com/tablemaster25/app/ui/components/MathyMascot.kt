package com.tablemaster25.app.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class MathyMood {
    HAPPY,
    CELEBRATE,
    ENCOURAGE,
    THINKING,
    BOSS_ALERT
}

@Composable
fun MathyBanner(
    message: String,
    mood: MathyMood = MathyMood.HAPPY,
    skinId: String = "robot_classic",
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.horizontalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), RoundedCornerShape(22.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MathyRobotAvatar(
            mood = mood,
            skinId = skinId,
            size = 64.dp
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "MATHY",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
fun MathyRobotAvatar(
    mood: MathyMood = MathyMood.HAPPY,
    skinId: String = "robot_classic",
    size: Dp = 72.dp,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "mathy_anim")
    val bobOffset by infiniteTransition.animateFloat(
        initialValue = -3f,
        targetValue = 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bob"
    )
    val blinkProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 3200
                0f at 0
                0f at 2850
                1f at 3000
                0f at 3150
            },
            repeatMode = RepeatMode.Restart
        ),
        label = "blink"
    )
    val antennaGlow by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "antenna"
    )

    val chassisColor = when (skinId) {
        "robot_gold" -> Color(0xFFFFD166)
        "robot_emerald" -> Color(0xFF06D6A0)
        "robot_cosmic" -> Color(0xFF9D4EDD)
        else -> Color(0xFF4CC9F0)
    }

    val eyeColor = when (mood) {
        MathyMood.CELEBRATE -> Color(0xFFFFD166)
        MathyMood.ENCOURAGE -> Color(0xFF4CC9F0)
        MathyMood.BOSS_ALERT -> Color(0xFFFF6B6B)
        MathyMood.THINKING -> Color(0xFFB8C0FF)
        MathyMood.HAPPY -> Color(0xFF06D6A0)
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val dy = if (mood == MathyMood.CELEBRATE) bobOffset * 2.2f else bobOffset

        // Antenna stem + glowing orb
        drawLine(
            color = Color(0xFFFFD166),
            start = Offset(w * 0.5f, h * 0.22f + dy),
            end = Offset(w * 0.5f, h * 0.08f + dy),
            strokeWidth = w * 0.05f,
            cap = StrokeCap.Round
        )
        drawCircle(
            color = eyeColor.copy(alpha = antennaGlow),
            radius = w * 0.075f,
            center = Offset(w * 0.5f, h * 0.08f + dy)
        )

        // Ears
        drawRoundRect(
            color = Color(0xFF7209B7),
            topLeft = Offset(w * 0.08f, h * 0.42f + dy),
            size = Size(w * 0.1f, h * 0.22f),
            cornerRadius = CornerRadius(w * 0.05f)
        )
        drawRoundRect(
            color = Color(0xFF7209B7),
            topLeft = Offset(w * 0.82f, h * 0.42f + dy),
            size = Size(w * 0.1f, h * 0.22f),
            cornerRadius = CornerRadius(w * 0.05f)
        )

        // Head chassis
        drawRoundRect(
            color = chassisColor,
            topLeft = Offset(w * 0.16f, h * 0.22f + dy),
            size = Size(w * 0.68f, h * 0.58f),
            cornerRadius = CornerRadius(w * 0.16f)
        )

        // Dark visor
        drawRoundRect(
            color = Color(0xFF0D132B),
            topLeft = Offset(w * 0.24f, h * 0.31f + dy),
            size = Size(w * 0.52f, h * 0.28f),
            cornerRadius = CornerRadius(w * 0.09f)
        )

        // Eyes (blinking or expressive)
        val eyeHeightFactor = (1f - blinkProgress * 0.85f).coerceAtLeast(0.15f)
        val eyeRadius = w * 0.065f
        if (mood == MathyMood.CELEBRATE) {
            // Happy "^ ^" eyes
            val leftEye = Path().apply {
                moveTo(w * 0.32f, h * 0.47f + dy)
                lineTo(w * 0.38f, h * 0.40f + dy)
                lineTo(w * 0.44f, h * 0.47f + dy)
            }
            val rightEye = Path().apply {
                moveTo(w * 0.56f, h * 0.47f + dy)
                lineTo(w * 0.62f, h * 0.40f + dy)
                lineTo(w * 0.68f, h * 0.47f + dy)
            }
            drawPath(leftEye, eyeColor, style = Stroke(width = w * 0.045f, cap = StrokeCap.Round))
            drawPath(rightEye, eyeColor, style = Stroke(width = w * 0.045f, cap = StrokeCap.Round))
        } else {
            drawOval(
                color = eyeColor,
                topLeft = Offset(w * 0.38f - eyeRadius, h * 0.45f - eyeRadius * eyeHeightFactor + dy),
                size = Size(eyeRadius * 2, eyeRadius * 2 * eyeHeightFactor)
            )
            drawOval(
                color = eyeColor,
                topLeft = Offset(w * 0.62f - eyeRadius, h * 0.45f - eyeRadius * eyeHeightFactor + dy),
                size = Size(eyeRadius * 2, eyeRadius * 2 * eyeHeightFactor)
            )
        }

        // Mouth
        val mouthPath = Path().apply {
            when (mood) {
                MathyMood.ENCOURAGE, MathyMood.THINKING -> {
                    moveTo(w * 0.40f, h * 0.68f + dy)
                    lineTo(w * 0.60f, h * 0.68f + dy)
                }
                MathyMood.BOSS_ALERT -> {
                    moveTo(w * 0.38f, h * 0.70f + dy)
                    lineTo(w * 0.44f, h * 0.65f + dy)
                    lineTo(w * 0.50f, h * 0.70f + dy)
                    lineTo(w * 0.56f, h * 0.65f + dy)
                    lineTo(w * 0.62f, h * 0.70f + dy)
                }
                else -> {
                    moveTo(w * 0.38f, h * 0.65f + dy)
                    quadraticTo(w * 0.50f, h * 0.75f + dy, w * 0.62f, h * 0.65f + dy)
                }
            }
        }
        drawPath(mouthPath, Color(0xFF0D132B), style = Stroke(width = w * 0.045f, cap = StrokeCap.Round))

        // Shoulders
        drawRoundRect(
            color = Color(0xFF4361EE),
            topLeft = Offset(w * 0.25f, h * 0.83f + dy * 0.4f),
            size = Size(w * 0.50f, h * 0.14f),
            cornerRadius = CornerRadius(w * 0.06f)
        )
    }
}
