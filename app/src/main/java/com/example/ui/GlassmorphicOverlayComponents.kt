package com.example.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalOmniColors

/**
 * Adaptive Material 3 glassmorphic container with frosted vertical gradient,
 * specular top-to-bottom luminous rim border, and soft atmospheric radial glows
 * that seamlessly adapt to Light and Dark themes.
 */
@Composable
fun GlassmorphicContainer(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(30.dp),
    shadowElevation: Dp = 18.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val omniColors = LocalOmniColors.current

    val glassFill = Brush.verticalGradient(
        colors = listOf(
            omniColors.glassSurfaceTop,
            omniColors.glassSurface,
            omniColors.glassSurfaceBottom
        )
    )

    val specularBorder = Brush.linearGradient(
        colors = listOf(
            omniColors.glassBorderHighlight,
            omniColors.glassBorder,
            omniColors.glassBorderEdge
        ),
        start = Offset(0f, 0f),
        end = Offset(900f, 900f)
    )

    Surface(
        modifier = modifier
            .shadow(
                elevation = shadowElevation,
                shape = shape,
                ambientColor = MaterialTheme.colorScheme.primary.copy(alpha = if (omniColors.isDark) 0.45f else 0.22f),
                spotColor = MaterialTheme.colorScheme.secondary.copy(alpha = if (omniColors.isDark) 0.35f else 0.18f)
            )
            .clip(shape)
            .border(
                width = 1.25.dp,
                brush = specularBorder,
                shape = shape
            ),
        shape = shape,
        color = Color.Transparent
    ) {
        Box(
            modifier = Modifier
                .background(glassFill)
                .drawBehind {
                    // Subtle atmospheric glass refraction glows adapting to Light/Dark theme
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(omniColors.glassGlowPrimary, Color.Transparent),
                            center = Offset(size.width * 0.18f, size.height * 0.12f),
                            radius = size.maxDimension * 0.55f
                        ),
                        center = Offset(size.width * 0.18f, size.height * 0.12f),
                        radius = size.maxDimension * 0.55f
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(omniColors.glassGlowSecondary, Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.88f),
                            radius = size.maxDimension * 0.50f
                        ),
                        center = Offset(size.width * 0.85f, size.height * 0.88f),
                        radius = size.maxDimension * 0.50f
                    )
                },
            content = content
        )
    }
}

/**
 * Tactile frosted drag handle pill for the top of the glassmorphic assistant sheet.
 */
@Composable
fun GlassDragHandle(modifier: Modifier = Modifier) {
    val omniColors = LocalOmniColors.current
    Box(
        modifier = modifier
            .width(42.dp)
            .height(4.5.dp)
            .clip(RoundedCornerShape(50))
            .background(
                if (omniColors.isDark) {
                    Color.White.copy(alpha = 0.28f)
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
                }
            )
    )
}

/**
 * Compact 58.dp glassmorphic floating activation orb used both inside the system-wide
 * draggable overlay service and as an in-app quick activation trigger.
 */
@Composable
fun GlassmorphicFloatingOrb(
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    size: Dp = 58.dp,
    isPulsing: Boolean = true,
    testTagName: String = "glass_floating_orb"
) {
    val omniColors = LocalOmniColors.current
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary

    val infiniteTransition = rememberInfiniteTransition(label = "floatingOrbBreath")
    val breathAlpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.62f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathAlpha"
    )

    val rimBrush = Brush.linearGradient(
        colors = listOf(
            omniColors.glassBorderHighlight,
            primary.copy(alpha = if (omniColors.isDark) 0.72f else 0.55f),
            secondary.copy(alpha = if (omniColors.isDark) 0.65f else 0.45f)
        )
    )

    val fillBrush = Brush.radialGradient(
        colors = listOf(
            omniColors.glassSurfaceTop,
            omniColors.glassSurfaceBottom
        )
    )

    val clickableModifier = if (onClick != null) {
        Modifier.clickable(
            role = Role.Button,
            onClickLabel = stringResource(R.string.cd_floating_orb),
            onClick = onClick
        )
    } else {
        Modifier
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .size(size)
            .shadow(
                elevation = 12.dp,
                shape = CircleShape,
                ambientColor = primary.copy(alpha = 0.45f),
                spotColor = secondary.copy(alpha = 0.45f)
            )
            .clip(CircleShape)
            .background(fillBrush)
            .border(BorderStroke(1.5.dp, rimBrush), CircleShape)
            .then(clickableModifier)
            .testTag(testTagName)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (isPulsing) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primary.copy(alpha = breathAlpha * 0.40f),
                            secondary.copy(alpha = breathAlpha * 0.22f),
                            Color.Transparent
                        )
                    ),
                    radius = this.size.minDimension * 0.48f
                )
            }
            // Subtle top specular highlight arc for frosted glass realism
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (omniColors.isDark) 0.20f else 0.55f),
                        Color.Transparent
                    ),
                    startY = 0f,
                    endY = this.size.height * 0.5f
                ),
                radius = this.size.minDimension * 0.44f
            )
        }

        Surface(
            shape = CircleShape,
            color = primary.copy(alpha = if (omniColors.isDark) 0.88f else 0.92f),
            modifier = Modifier.size(size * 0.66f)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.Mic,
                    contentDescription = stringResource(R.string.cd_floating_orb),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(size * 0.38f)
                )
            }
        }
    }
}

/**
 * Audio-reactive glassmorphic mic orb inside VoiceOverlayActivity.
 * Smoothly animates dual acoustic rings driven by SpeechRecognizer RMS dB levels.
 */
@Composable
fun GlassmorphicMicOrb(
    isListening: Boolean,
    isProcessing: Boolean,
    rmsDb: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val error = MaterialTheme.colorScheme.error
    val omniColors = LocalOmniColors.current

    val normalizedRms by animateFloatAsState(
        targetValue = if (isListening) (rmsDb.coerceIn(0f, 12f) / 12f) else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 300f),
        label = "rmsNormalized"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "micPulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(98.dp)
    ) {
        if (isListening || isProcessing) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val activeColor = if (isListening) secondary else tertiary
                val outerRadius = (size.minDimension / 2f) *
                    (0.76f + (pulse - 0.86f) * 0.45f + normalizedRms * 0.20f).coerceAtMost(1.0f)
                val innerRingRadius = size.minDimension * (0.37f + normalizedRms * 0.08f)

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            activeColor.copy(alpha = if (omniColors.isDark) 0.40f else 0.30f),
                            primary.copy(alpha = 0.14f),
                            Color.Transparent
                        )
                    ),
                    radius = outerRadius
                )
                drawCircle(
                    color = activeColor.copy(alpha = 0.55f),
                    radius = innerRingRadius,
                    style = Stroke(width = 3.5f)
                )
                drawCircle(
                    color = primary.copy(alpha = 0.28f),
                    radius = (innerRingRadius * 1.18f).coerceAtMost(size.minDimension * 0.48f),
                    style = Stroke(width = 2f)
                )
            }
        }

        // Outer glass halo bezel
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(omniColors.glassInnerCard)
                .border(
                    width = 1.25.dp,
                    color = omniColors.glassBorderHighlight,
                    shape = CircleShape
                )
        ) {
            Button(
                onClick = onClick,
                shape = CircleShape,
                contentPadding = PaddingValues(0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = when {
                        isProcessing -> error
                        isListening -> secondary
                        else -> primary
                    },
                    contentColor = when {
                        isProcessing -> MaterialTheme.colorScheme.onError
                        isListening -> MaterialTheme.colorScheme.onSecondary
                        else -> MaterialTheme.colorScheme.onPrimary
                    }
                ),
                modifier = Modifier
                    .size(60.dp)
                    .testTag("overlay_mic_button")
            ) {
                Icon(
                    imageVector = if (isListening || isProcessing) Icons.Filled.Stop else Icons.Filled.Mic,
                    contentDescription = stringResource(R.string.cd_voice_mic),
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}
