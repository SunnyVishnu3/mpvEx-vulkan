package app.gyrolet.mpvrx.ui.background

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/** Layered, flowing curtains. All movement is continuous, including the glow and star pulses. */
internal fun DrawScope.drawAurora(t: Float, tilt: Offset, p: BackdropPalette, drawing: BackdropDrawingState) {
  val w = size.width
  val h = size.height
  val path = drawing.path
  val shift = Offset(tilt.x * 18.dp.toPx(), tilt.y * 12.dp.toPx())
  val glow = Offset(w * (0.66f + 0.12f * sin(t * 0.08f)), h * 0.22f) + shift * 0.4f
  drawUnitBrushCircle(p.glowBrush(0), center = glow, radiusX = w * 0.85f, alpha = 0.14f)
  val ribbonBrushes = drawing.auroraBrushes(w, p)
  for (ribbon in 0 until 4) {
    val phase = t * (0.10f + ribbon * 0.018f) + ribbon * 1.7f
    val centerY = h * (0.24f + ribbon * 0.13f) + shift.y
    val amplitude = h * (0.07f + 0.025f * sin(phase * 0.7f))
    path.rewind()
    val steps = 32
    for (step in 0..steps) {
      val x = w * (-0.12f + 1.24f * step / steps) + shift.x
      val u = step.toFloat() / steps
      val y = centerY + sin(u * TAU * 0.8f + phase) * amplitude + cos(u * TAU * 1.5f - phase * 0.8f) * amplitude * 0.3f
      if (step == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    val breath = 0.75f + 0.25f * sin(t * 0.24f + ribbon)
    val brush = ribbonBrushes[ribbon] ?: continue
    // Soft translucent curtains with a readable, narrow core; still no blur pass.
    drawPath(path, brush, style = Stroke(width = (32f + ribbon * 7f).dp.toPx(), cap = StrokeCap.Round), alpha = 0.32f * breath)
    drawPath(path, brush, style = Stroke(width = (12f + ribbon * 3f).dp.toPx(), cap = StrokeCap.Round), alpha = 0.62f * breath)
    drawPath(path, brush, style = Stroke(width = (2.5f + ribbon).dp.toPx(), cap = StrokeCap.Round), alpha = breath)
  }
  for (i in 0 until backdropCount(26, minimum = 15, maximum = 34)) {
    val center = Offset(w * hash01(i, 31), h * hash01(i, 32)) + shift * (0.25f + 0.35f * hash01(i, 33))
    val pulse = wave01(t * (0.4f + hash01(i, 34) * 0.5f) + hash01(i, 35) * TAU)
    drawCircle(p.ink.copy(alpha = 0.12f + 0.34f * pulse), radius = (0.6f + hash01(i, 36)).dp.toPx(), center = center)
  }
}
