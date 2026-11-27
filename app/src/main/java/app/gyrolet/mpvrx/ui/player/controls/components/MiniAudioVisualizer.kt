package app.gyrolet.mpvrx.ui.player.controls.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos

private val RESTING_HEIGHTS = floatArrayOf(0.30f, 0.65f, 0.25f, 0.45f)
private val MIN_HEIGHTS = floatArrayOf(0.20f, 0.40f, 0.20f, 0.30f)
private val MAX_HEIGHTS = floatArrayOf(0.95f, 1.00f, 0.85f, 0.75f)
private val HALF_PERIODS_SEC = floatArrayOf(0.48f, 0.62f, 0.40f, 0.54f)

/**
 * A sleek mini audio visualizer bar indicator that animates when playing
 * and pauses smoothly at resting height when playback is paused.
 *
 * All animation values are read exclusively inside the Draw phase ([Canvas]) so
 * neither playback frames nor pause transitions trigger Compose recompositions.
 */
@Composable
fun MiniAudioVisualizer(
  isPlaying: Boolean,
  modifier: Modifier = Modifier,
  color: Color = MaterialTheme.colorScheme.primary,
  barCount: Int = 3,
  barWidth: Dp = 2.5.dp,
  barSpacing: Dp = 2.dp,
) {
  val lifecycleOwner = LocalLifecycleOwner.current
  val activeWeight = remember { Animatable(if (isPlaying) 1f else 0f) }
  val phaseSeconds = remember { mutableFloatStateOf(0f) }

  LaunchedEffect(isPlaying, lifecycleOwner) {
    if (!isPlaying) {
      if (activeWeight.value != 0f) {
        activeWeight.animateTo(
          targetValue = 0f,
          animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        )
      }
      return@LaunchedEffect
    }

    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
      val weightJob =
        launch {
          if (activeWeight.value != 1f) {
            activeWeight.animateTo(
              targetValue = 1f,
              animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
            )
          }
        }
      try {
        var lastNanos = 0L
        while (isActive) {
          withFrameNanos { now ->
            if (lastNanos != 0L) {
              val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.1f)
              phaseSeconds.floatValue += dt
            }
            lastNanos = now
          }
        }
      } finally {
        weightJob.cancel()
      }
    }
  }

  Canvas(modifier = modifier) {
    val count = barCount.coerceIn(2, 4)
    val widthPx = barWidth.toPx()
    val spacingPx = barSpacing.toPx()
    val totalWidth = count * widthPx + (count - 1) * spacingPx
    val startX = (size.width - totalWidth) / 2f
    val cornerRadius = CornerRadius(widthPx / 2f, widthPx / 2f)
    val weight = activeWeight.value
    val t = phaseSeconds.floatValue
    val pi = PI.toFloat()

    for (i in 0 until count) {
      val idx = i and 3
      val resting = RESTING_HEIGHTS[idx]
      val barHeightFraction =
        if (weight <= 0f) {
          resting
        } else {
          val wave = 0.5f - 0.5f * cos((t / HALF_PERIODS_SEC[idx]) * pi)
          val active = MIN_HEIGHTS[idx] + (MAX_HEIGHTS[idx] - MIN_HEIGHTS[idx]) * wave
          resting + (active - resting) * weight
        }.coerceIn(0.15f, 1f)
      val barHeight = size.height * barHeightFraction
      val x = startX + i * (widthPx + spacingPx)
      val y = size.height - barHeight

      drawRoundRect(
        color = color,
        topLeft = Offset(x, y),
        size = Size(widthPx, barHeight),
        cornerRadius = cornerRadius,
      )
    }
  }
}
