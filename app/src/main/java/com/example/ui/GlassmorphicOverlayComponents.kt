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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalOmniColors
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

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

/**
 * Maps Android SpeechRecognizer RMS dB values (typically -2f to +10f dB) into a clean 0f..1f level.
 */
internal fun normalizeMicRms(rmsDb: Float): Float {
    if (!rmsDb.isFinite()) return 0f
    return ((rmsDb + 2f) / 12f).coerceIn(0f, 1f)
}

/**
 * Lightweight, zero-allocation audio-reactive waveform visualizer designed for 2-3 GB RAM devices.
 * - Pre-allocates a single FloatArray of symmetric center-weighted bars (no per-frame heap churn).
 * - Uses simple rounded Canvas drawLine calls with a cached horizontal gradient brush.
 * - Completely pauses its animation coroutine when idle (0% CPU/GPU usage when not capturing).
 */
@Composable
fun AudioWaveformVisualizer(
    isListening: Boolean,
    isProcessing: Boolean,
    rmsDb: Float,
    modifier: Modifier = Modifier,
    barCount: Int = 23
) {
    val omniColors = LocalOmniColors.current
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val idleBarColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(
        alpha = if (omniColors.isDark) 0.30f else 0.24f
    )
    val a11yDescription = stringResource(R.string.cd_audio_waveform)

    val safeBarCount = remember(barCount) { if (barCount % 2 == 0) barCount + 1 else barCount.coerceAtLeast(7) }
    val centerIndex = safeBarCount / 2

    // Precomputed bell-curve spatial weights so center bars respond strongest like a real voice wave
    val spatialWeights = remember(safeBarCount) {
        FloatArray(safeBarCount) { i ->
            val normDist = abs(i - centerIndex).toFloat() / centerIndex.coerceAtLeast(1)
            exp(-2.4 * normDist * normDist).toFloat().coerceIn(0.22f, 1f)
        }
    }

    // Single reusable amplitude buffer updated in-place to avoid garbage collection during capture
    val barLevels = remember(safeBarCount) { FloatArray(safeBarCount) { 0.08f } }
    var frameTick by remember { mutableIntStateOf(0) }

    val latestRms by rememberUpdatedState(rmsDb)

    LaunchedEffect(isListening, isProcessing) {
        var phase = 0f
        var smoothedLevel = 0.08f

        if (!isListening && !isProcessing) {
            // Smoothly settle bars back to a calm resting line, then stop ticking completely
            repeat(8) {
                var stillMoving = false
                for (i in 0 until safeBarCount) {
                    barLevels[i] = barLevels[i] * 0.65f + 0.08f * 0.35f
                    if (abs(barLevels[i] - 0.08f) > 0.01f) stillMoving = true
                }
                frameTick++
                if (!stillMoving) return@LaunchedEffect
                delay(36L)
            }
            for (i in 0 until safeBarCount) barLevels[i] = 0.08f
            frameTick++
            return@LaunchedEffect
        }

        while (true) {
            phase += if (isListening) 0.42f else 0.24f
            if (isListening) {
                val target = normalizeMicRms(latestRms)
                // Fast attack for immediate feedback, gentle decay for smooth motion
                val alpha = if (target > smoothedLevel) 0.55f else 0.26f
                smoothedLevel += (target - smoothedLevel) * alpha

                // Ripple outward from center so spoken syllables travel visibly across the spectrum
                for (offset in centerIndex downTo 1) {
                    barLevels[centerIndex + offset] = barLevels[centerIndex + offset - 1] * 0.90f
                    barLevels[centerIndex - offset] = barLevels[centerIndex - offset + 1] * 0.90f
                }

                // Subtle idle breathing floor so the user knows the mic is live even during brief pauses
                val liveFloor = 0.14f + 0.06f * (0.5f + 0.5f * sin(phase))
                val centerAmplitude = (liveFloor + smoothedLevel * 0.86f).coerceIn(0.10f, 1f)
                barLevels[centerIndex] = centerAmplitude
            } else {
                // Calm traveling shimmer while Gemini AI or local router processes
                for (i in 0 until safeBarCount) {
                    val wave = 0.5f + 0.5f * sin(phase - i * 0.45f)
                    barLevels[i] = (0.14f + wave * 0.36f * spatialWeights[i]).coerceIn(0.10f, 0.72f)
                }
            }

            frameTick++
            delay(40L) // ~25 FPS: crisp visual reactivity at a fraction of 60 FPS GPU cost
        }
    }

    val activeBrush = remember(isListening, primary, secondary, tertiary) {
        if (isListening) {
            Brush.horizontalGradient(listOf(primary, secondary, primary))
        } else {
            Brush.horizontalGradient(listOf(primary.copy(alpha = 0.75f), tertiary, primary.copy(alpha = 0.75f)))
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = omniColors.glassInnerCard,
        border = BorderStroke(
            width = 1.dp,
            color = if (isListening) {
                secondary.copy(alpha = 0.42f)
            } else {
                omniColors.glassBorderEdge
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .semantics { contentDescription = a11yDescription }
            .testTag("overlay_waveform_visualizer")
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // Read tick inside draw scope so only the Canvas redraws, skipping parent recomposition
            @Suppress("UNUSED_VARIABLE")
            val tick = frameTick

            val count = safeBarCount
            val strokePx = (size.width / (count * 2.15f)).coerceIn(3.5f, 8.5f)
            val usableWidth = (size.width - strokePx).coerceAtLeast(1f)
            val stepX = if (count > 1) usableWidth / (count - 1) else 0f
            val centerY = size.height / 2f
            val maxHalfHeight = (size.height - strokePx).coerceAtLeast(4f) / 2f
            val minHalfHeight = (strokePx * 0.35f).coerceAtLeast(2f)

            val isActive = isListening || isProcessing
            for (i in 0 until count) {
                val x = strokePx / 2f + i * stepX
                val weighted = (barLevels[i] * spatialWeights[i]).coerceIn(0.06f, 1f)
                val halfH = (minHalfHeight + (maxHalfHeight - minHalfHeight) * weighted)
                    .coerceAtMost(maxHalfHeight)

                if (isActive) {
                    drawLine(
                        brush = activeBrush,
                        start = Offset(x, centerY - halfH),
                        end = Offset(x, centerY + halfH),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round
                    )
                } else {
                    drawLine(
                        color = idleBarColor,
                        start = Offset(x, centerY - minHalfHeight),
                        end = Offset(x, centerY + minHalfHeight),
                        strokeWidth = strokePx,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}
