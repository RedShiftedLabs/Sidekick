package com.genymobile.scrcpy.companion.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

object RelayMotionSpecs {
    val contentSizeSpring = spring<IntSize>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )

    val colorSpring = spring<Color>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )

    private val tabSlideSpring = spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

    fun expandEnter(reducedMotion: Boolean): EnterTransition =
        if (reducedMotion) {
            fadeIn(tween(0))
        } else {
            fadeIn(tween(200)) + expandVertically(animationSpec = contentSizeSpring)
        }

    fun shrinkExit(reducedMotion: Boolean): ExitTransition =
        if (reducedMotion) {
            fadeOut(tween(0))
        } else {
            fadeOut(tween(150)) + shrinkVertically(animationSpec = contentSizeSpring)
        }

    /**
     * Directional horizontal slide + fade transition for peer top-level tabs.
     */
    fun directionalTabTransform(
        forward: Boolean,
        reducedMotion: Boolean,
        slideOffsetPx: Int,
    ): ContentTransform = if (reducedMotion) {
        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
    } else {
        val enter = slideInHorizontally(
            animationSpec = tabSlideSpring,
            initialOffsetX = { if (forward) slideOffsetPx else -slideOffsetPx },
        ) + fadeIn(tween(220))
        val exit = slideOutHorizontally(
            animationSpec = tween(160),
            targetOffsetX = { if (forward) -slideOffsetPx / 2 else slideOffsetPx / 2 },
        ) + fadeOut(tween(140))
        enter togetherWith exit
    }

    fun crossfadeTransform(reducedMotion: Boolean): ContentTransform =
        if (reducedMotion) {
            fadeIn(tween(0)) togetherWith fadeOut(tween(0))
        } else {
            fadeIn(tween(180)) togetherWith fadeOut(tween(120))
        }
}

/**
 * Tactile spring press-scale micro-interaction isolated to the graphics layer so animations never
 * trigger recomposition or steal click/scroll pointer events from the target control.
 */
fun Modifier.pressScale(
    enabled: Boolean = true,
    pressedScale: Float = 0.97f,
    reducedMotion: Boolean? = null,
    interactionSource: InteractionSource? = null,
): Modifier = composed {
    val effectiveReduced = reducedMotion ?: rememberReducedMotion()
    if (!enabled || effectiveReduced) {
        return@composed this
    }

    var pointerPressed by remember { mutableStateOf(false) }
    val interactionPressed = interactionSource?.collectIsPressedAsState()?.value == true
    val isPressed = if (interactionSource != null) interactionPressed else pointerPressed

    val scaleState = animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "press_scale",
    )

    val pointerMod = if (interactionSource == null) {
        Modifier.pointerInput(enabled) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pointerPressed = true
                try {
                    while (true) {
                        val event = awaitPointerEvent(pass = PointerEventPass.Final)
                        val allUp = event.changes.none { it.pressed }
                        val exited = event.type == PointerEventType.Exit
                        val scrollConsumed = event.changes.any {
                            it.isConsumed && it.positionChange() != Offset.Zero
                        }
                        if (allUp || exited || scrollConsumed) {
                            break
                        }
                    }
                } finally {
                    pointerPressed = false
                }
            }
        }
    } else {
        Modifier
    }

    this
        .then(pointerMod)
        .graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }
}

/**
 * Observes the platform Animator Duration Scale setting so all non-essential and infinite
 * animations respect Android's "Remove animations" accessibility preference.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    if (LocalInspectionMode.current) return false
    val context = LocalContext.current
    val resolver = remember(context) { context.contentResolver }

    fun readReduced(): Boolean = runCatching {
        val scale = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        scale == 0f || !ValueAnimator.areAnimatorsEnabled()
    }.getOrDefault(false)

    var reduced by remember(resolver) { mutableStateOf(readReduced()) }

    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = readReduced()
            }
        }
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        runCatching {
            resolver.registerContentObserver(uri, false, observer)
        }
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    return reduced
}

/**
 * State-read-isolated live status dot with a calm, GPU-accelerated pulse halo when active.
 */
@Composable
fun LivePulseDot(
    color: Color,
    animate: Boolean,
    modifier: Modifier = Modifier,
    dotSize: Dp = 8.dp,
) {
    val haloSize = dotSize * 2.25f
    Box(
        modifier = modifier.size(haloSize),
        contentAlignment = Alignment.Center,
    ) {
        if (animate) {
            val transition = rememberInfiniteTransition(label = "live_pulse")
            val progressState = transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1600, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "pulse_progress",
            )
            Box(
                modifier = Modifier
                    .size(dotSize)
                    .graphicsLayer {
                        val p = progressState.value
                        val scale = 1f + (p * 1.15f)
                        scaleX = scale
                        scaleY = scale
                        alpha = (1f - p) * 0.45f
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
        Box(
            modifier = Modifier
                .size(dotSize)
                .clip(CircleShape)
                .background(color),
        )
    }
}
