/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * Imported and adapted from mpvEx (app.marlboroadvance.mpvex).
 */

package app.gyrolet.mpvrx.ui.player

import android.util.Log
import app.gyrolet.mpvrx.preferences.PlayerPreferences
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Manages ambient mode functionality imported from mpvEx.
 * Handles YouTube-style GPU shader generation, video scaling, and parameter management.
 */
class AmbientModeManager(
  private val playerPreferences: PlayerPreferences,
  private val cacheDir: File,
  private val scope: CoroutineScope,
  private val onShowText: (String) -> Unit,
) {
  companion object {
    private const val TAG = "AmbientModeManager"

    private fun glslFloat(value: Double): String {
      val normalized = if (abs(value) < 0.0000005) 0.0 else value
      val formatted =
        String.format(Locale.US, "%.8f", normalized)
          .trimEnd('0')
          .trimEnd('.')
      return if (formatted.contains('.')) formatted else "$formatted.0"
    }

    /**
     * Builds a two-pass YouTube 2 ambient GLSL shader with Cinema-inspired improvements
     * from the original fx_ambient reference implementation.
     *
     * Design (two mpv hook passes in one file):
     *
     * Pass 1 — EMA History Accumulator (//!SAVE yt2_hist):
     *   Implements the temporal EMA from fx_ambient's fx_ema.comp:
     *     hist = mix(hist, current_frame, alpha)
     *   where alpha = 0.09 gives ~350 ms cinematic crossfade at 24 fps and
     *   ~133 ms at 60 fps.  Scene cuts become soft crossfades, film grain and
     *   noise are averaged away; per-frame flicker is structurally impossible.
     *   Runs at 1/8 output resolution — hardware bilinear downsampling means
     *   each history texel already averages an 8×8 block of output pixels.
     *
     * Pass 2 — Cinema-Style Bar Fill (//!HOOK OUTPUT):
     *   Borrowed from fx_ambient cinema():
     *   - Bar-depth-normalised distance in UV space (dn = dist / bar_half_width):
     *     dn = 0 at the video edge, dn = 1 at the screen bezel — the fade always
     *     reaches true black before the physical screen edge regardless of bar size.
     *   - Cinema UV mapping: the picture is enlarged and centred behind the full
     *     viewport so centre-screen content lights up all bars (not just corners).
     *   - Samples the EMA history texture using textureLod(yt2_hist_raw, ...) which
     *     is the correct mpv hook API for LoD-controlled sampling of a BIND'd texture.
     *   - LoD grows with dn so blur widens deeper into the bar, mirroring
     *     bsplineF(uHist, uv, mix(2.0, 3.4, smoothstep(dn))) in fx_ambient.
     *   - vibrance() saturation: same function as fx_common, saturates about each
     *     pixel's own luma so neutrals stay neutral.
     *   - rolloff() highlight compression: bright scenes never turn the bars into a
     *     glaring white slab (k = 0.55, identical to fx_ambient cinema / glow).
     *   - Cinema fade curve: pow(1 - sdn, 1.15) — calmer falloff that holds colour
     *     deep into the bar then drops to black (sdn = smoothstep(dn) cached once).
     *   - ditherOut() (fx_common): amplitude-scaled noise so pure black is true black.
     *
     * @param sx  horizontal video-scale factor (osd-width / picture-width)
     * @param sy  vertical   video-scale factor (osd-height / picture-height)
     * @param cx  picture centre X in [0,1] screen UV (default 0.5)
     * @param cy  picture centre Y in [0,1] screen UV (default 0.5)
     */
    fun buildAmbientShader(
      sx: Double,
      sy: Double,
      cx: Double = 0.5,
      cy: Double = 0.5,
      samples: Int = 8,       // unused — kept for API compat
      satBoost: Float = 1.08f,
      intensity: Float = 0.55f,
      fadeCurve: Float = 1.15f,
    ): String {
      val glslSx = glslFloat(sx)
      val glslSy = glslFloat(sy)
      val glslCx = glslFloat(cx)
      val glslCy = glslFloat(cy)
      val glslSatBoost = glslFloat(satBoost.toDouble())
      val glslIntensity = glslFloat(intensity.toDouble())
      val glslFadeCurve = glslFloat(fadeCurve.toDouble())

      // Bar half-widths in [0,1] video-UV space.
      //   Horizontal bars (top/bottom): barH = (1 - 1/sy) / 2.
      //   Vertical bars   (left/right): barV = (1 - 1/sx) / 2.
      // When a dimension fills the viewport (scale == 1.0) the bar is 0, so the
      // dn >= 1 early-out fires immediately and no ambient is drawn there.
      // Max clamped to 0.499 to prevent a zero bar_thick divide in the shader
      // when sx/sy are exactly 1.0 (guarded separately by the 0.001 floor in GLSL).
      val barH = ((1.0 - 1.0 / sy) / 2.0).coerceIn(0.0, 0.499)
      val barV = ((1.0 - 1.0 / sx) / 2.0).coerceIn(0.0, 0.499)
      val glslBarH = glslFloat(barH)
      val glslBarV = glslFloat(barV)

      // EMA alpha: mix(old, new, alpha)
      // Mirrors fx_ema.comp formula: alpha = 1 - exp(-dt/tau), tau = 0.3 s, dt = 1/30 s -> 0.097.
      // 0.09 is a good balance: fast enough to track scene changes in ~300 ms,
      // slow enough to suppress grain and fast-flash strobing.
      val glslEmaAlpha = glslFloat(0.09)

      return """
//!DESC YouTube 2 – EMA History (Cinema temporal smoothing, pass 1/2)
//!HOOK OUTPUT
//!BIND HOOKED
//!BIND yt2_hist
//!SAVE yt2_hist
//!WIDTH HOOKED.w 8 /
//!HEIGHT HOOKED.h 8 /

// Temporal EMA: hist = mix(hist, current, alpha)
// Mirrors fx_ambient fx_ema.comp: a hard scene cut becomes a quick crossfade;
// grain/noise are averaged away; per-frame flicker is structurally impossible.
// Runs at 1/8 output resolution. Hardware bilinear on the HOOKED bind gives a
// free 8x8 average, so each history texel represents a smooth block of the frame.
vec4 hook() {
    highp vec3 current = HOOKED_tex(HOOKED_pos).rgb;
    highp vec3 history = yt2_hist_tex(HOOKED_pos).rgb;
    return vec4(mix(history, current, $glslEmaAlpha), 1.0);
}

//!DESC YouTube 2 – Cinema Bar Fill (fx_ambient Cinema-style, pass 2/2)
//!HOOK OUTPUT
//!BIND HOOKED
//!BIND yt2_hist

#define SCALE_X  $glslSx
#define SCALE_Y  $glslSy
#define CENTER_X $glslCx
#define CENTER_Y $glslCy
// Bar half-widths in video-UV space (0 when no bar on that axis)
#define BAR_H    $glslBarH
#define BAR_V    $glslBarV
// Cinema appearance knobs (match fx_ambient cinema defaults)
#define INTENSITY    $glslIntensity
#define SAT_BOOST    $glslSatBoost
#define FADE_CURVE   $glslFadeCurve

// --- Shared helpers — mirrors of fx_common.glsl ---

// Luminance (BT.709 coefficients)
highp float luma(highp vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Vibrance: saturate about the pixel's own luma (k>1 richer, k<1 calmer).
// Identical to fx_common vibrance() — avoids hue shift on neutrals.
highp vec3 vibrance(highp vec3 c, highp float k) {
    highp float l = luma(c);
    return max(vec3(l) + (c - vec3(l)) * k, vec3(0.0));
}

// Highlight roll-off (fx_common rolloff()): bright scenes stop glaring.
// c / (1 + k*luma) — dark/mid tones pass almost unchanged, highlights soften.
highp vec3 rolloff(highp vec3 c, highp float k) {
    return c * (1.0 / (1.0 + k * luma(c)));
}

// Interleaved Gradient Noise (Jimenez 2014): cheap, well-spread dither threshold.
highp float ign(highp vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

// ditherOut (fx_common): amplitude-scaled so pure black lands on true black.
// Noise amplitude scales to zero as the light fades — no speckle on the bezel.
highp vec3 ditherOut(highp vec3 c, highp vec2 p) {
    highp float amp = clamp(max(c.r, max(c.g, c.b)) * 255.0, 0.0, 1.0);
    return c + (ign(p) - 0.5) * (amp / 255.0);
}

vec4 hook() {
    highp vec2 uv = HOOKED_pos;

    // Remap screen UV -> video UV
    highp vec2 video_uv = (uv - vec2(CENTER_X, CENTER_Y)) * vec2(SCALE_X, SCALE_Y) + 0.5;

    highp vec2 half_texel = vec2(0.5) / HOOKED_size;
    highp vec2 safe_min   = half_texel;
    highp vec2 safe_max   = vec2(1.0) - half_texel;

    // Inside the video rectangle: return the live pixel unchanged.
    if (video_uv.x >= 0.0 && video_uv.x <= 1.0 &&
        video_uv.y >= 0.0 && video_uv.y <= 1.0) {
        return HOOKED_tex(clamp(video_uv, safe_min, safe_max));
    }

    // --- Bar-depth-normalised distance (after fx_ambient barGeom(), UV space) -----
    // dist_x/dist_y: how far outside the [0,1] video rect we are on each axis.
    // Both are in video-UV units [0, bar_half_width].
    highp float dist_x = max(0.0, max(-video_uv.x, video_uv.x - 1.0));
    highp float dist_y = max(0.0, max(-video_uv.y, video_uv.y - 1.0));

    // bar_thick: the half-width of the bar we are in, in the same UV units as dist_*.
    // Top/bottom letterbox bars -> BAR_H; left/right pillarbox bars -> BAR_V.
    // The 0.001 floor prevents divide-by-zero; the coerceIn on the Kotlin side
    // also ensures barH/barV are never negative.
    highp float bar_thick = (dist_y >= dist_x)
        ? max(BAR_H, 0.001)   // top / bottom letterbox bar
        : max(BAR_V, 0.001);  // left / right pillarbox bar

    // dn in [0,1]: 0 at the video edge, 1 at the far end of the bar.
    // length() gives a smooth circular distance even in corner regions where
    // both dist_x and dist_y are nonzero.
    // Denominator = bar_thick * reach; reach = mix(0.7, 1.6, 0.5) = 1.15 (fx_ambient default).
    highp float dn = length(vec2(dist_x, dist_y)) / (bar_thick * 1.15);

    // Fully beyond the glow reach: true black, skip all texture fetches.
    if (dn >= 1.0) return vec4(0.0, 0.0, 0.0, 1.0);

    // smoothstep(dn) cached once — used for both lod_bias and fade curve below.
    highp float sdn = smoothstep(0.0, 1.0, dn);

    // --- Cinema UV (fx_ambient cinema()): enlarge the picture behind the viewport.
    // The whole frame is projected outward from its centre, so centre-screen
    // content illuminates all bars — not just the four corners.
    // cinema_scale = 1.12 + 0.30 * reach (reach = 0.5) = 1.27 — same as fx_ambient.
    highp vec2 cinema_uv = clamp((video_uv - 0.5) / 1.27 + 0.5, safe_min, safe_max);

    // Sample the EMA history texture using textureLod() via yt2_hist_raw.
    // This is the correct mpv hook API for LoD-controlled sampling of a BIND'd texture:
    //   NAME_tex(pos)  = NAME_mul * textureLod(NAME_raw, pos, 0.0)
    //   For arbitrary LoD: NAME_mul * textureLod(NAME_raw, pos, lod)
    // LoD grows with sdn so blur widens deeper into the bar, mirroring
    // bsplineF(uHist, uv, mix(2.0, 3.4, sdn)) in fx_ambient.
    // yt2_hist is already at 1/8 resolution, so lod 0 here = heavily downsampled.
    highp float lod_bias = mix(0.0, 2.0, sdn);
    highp vec3 col = yt2_hist_mul * textureLod(yt2_hist_raw, cinema_uv, lod_bias).rgb;

    // --- Color grading (fx_ambient cinema / fx_common) ----------------------
    // vibrance first (saturate), then rolloff (suppress highlights).
    col = rolloff(vibrance(col, SAT_BOOST), 0.55);

    // --- Cinema fade curve (fx_ambient cinema()): pow(1 - sdn, FADE_CURVE)
    // Calmer than exponential: holds colour deep into the bar, then drops to black.
    highp float fade = pow(max(1.0 - sdn, 0.0), FADE_CURVE);
    highp vec3 ambient_rgb = col * (fade * INTENSITY);

    // --- Dither (fx_common ditherOut): amplitude-scaled, true black is true black.
    ambient_rgb = ditherOut(ambient_rgb, uv * HOOKED_size);

    return vec4(clamp(ambient_rgb, 0.0, 1.0), 1.0);
}
""".trimIndent()
    }
  }

  // ==================== State Management ====================

  private val _isAmbientEnabled = MutableStateFlow(playerPreferences.isAmbientEnabled.get())
  val isAmbientEnabled: StateFlow<Boolean> = _isAmbientEnabled.asStateFlow()

  private val _isAmbientLoading = MutableStateFlow(false)
  val isAmbientLoading: StateFlow<Boolean> = _isAmbientLoading.asStateFlow()

  private var lastAmbientScaleX = -1.0
  private var lastAmbientScaleY = -1.0
  private var ambientDebounceJob: Job? = null
  private var ambientShaderSeq = 0
  private var ambientShaderFile: File? = null

  // ==================== Public API ====================

  fun toggleAmbientMode() {
    _isAmbientEnabled.value = !_isAmbientEnabled.value

    // Save the Ambient Mode ON/OFF state permanently to preferences
    playerPreferences.isAmbientEnabled.set(_isAmbientEnabled.value)
    if (_isAmbientEnabled.value) {
      lastAmbientScaleX = -1.0 // Force rewrite
      updateAmbientStretch()
      onShowText("Ambience Mode: ON")
    } else {
      disableAmbientShader()
      onShowText("Ambience Mode: OFF")
    }
  }

  /** Called when the device orientation changes. Refreshes ambient shader for new dimensions. */
  fun onOrientationChanged(isPortrait: Boolean) {
    if (_isAmbientEnabled.value) {
      // Force shader refresh to adapt to new screen dimensions
      lastAmbientScaleX = -1.0
      lastAmbientScaleY = -1.0
      // Small delay to let the new OSD dimensions settle
      ambientDebounceJob?.cancel()
      ambientDebounceJob = scope.launch {
        delay(200)
        updateAmbientStretch()
      }
    }
  }

  /** Resets ambient mode to OFF when a new video file is loaded. */
  fun resetAmbientMode() {
    if (!_isAmbientEnabled.value) return
    
    // Ambient Mode Persistent Fix for Next/Previous files
    // DO NOT set _isAmbientEnabled.value = false
    // Just temporarily remove the old shader and reset the scale 
    // so the new video starts with a clean slate before recalculating.
    disableAmbientShader()
    lastAmbientScaleX = -1.0
    lastAmbientScaleY = -1.0
  }

  /**
   * Re-injects the ambient shader if ambient mode is currently ON.
   * Called after Anime4K shader changes, since setPropertyString("glsl-shaders", ...)
   * wipes ALL glsl-shaders including the ambient one.
   */
  fun restartAmbientIfActive() {
    if (!_isAmbientEnabled.value) return
    // The old ambient shader file was wiped by the glsl-shaders reset.
    // Clean up our local reference without trying to remove from MPV.
    ambientShaderFile?.delete()
    ambientShaderFile = null
    lastAmbientScaleX = -1.0  // Force rewrite
    // Small delay to let Anime4K shaders settle
    ambientDebounceJob?.cancel()
    ambientDebounceJob = scope.launch {
      delay(200)
      updateAmbientStretch()
    }
  }

  fun updateAmbientStretch() {
    if (!_isAmbientEnabled.value) return

    runCatching {
      val osdW = MPVLib.getPropertyInt("osd-width") ?: 1920
      val osdH = MPVLib.getPropertyInt("osd-height") ?: 1080

      var vidW = (MPVLib.getPropertyInt("video-params/w") ?: 1920).toDouble()
      var vidH = (MPVLib.getPropertyInt("video-params/h") ?: 1080).toDouble()
      val par  = MPVLib.getPropertyDouble("video-params/par") ?: 1.0
      val rot  = MPVLib.getPropertyInt("video-params/rotate") ?: 0

      val crop = MPVLib.getPropertyString("video-crop") ?: ""
      val cropMatch = Regex("""^(\d+)x(\d+)""").find(crop)
      if (cropMatch != null) {
        vidW = cropMatch.groupValues[1].toDouble()
        vidH = cropMatch.groupValues[2].toDouble()
      }

      if (osdW <= 0 || osdH <= 0 || vidW <= 0.0 || vidH <= 0.0) return

      vidW *= par
      if (rot == 90 || rot == 270) { val tmp = vidW; vidW = vidH; vidH = tmp }

      val screenAr = osdW.toDouble() / osdH.toDouble()
      val vidAr    = vidW / vidH
      
      val scaleX = if (screenAr > vidAr) screenAr / vidAr else 1.0
      val scaleY = if (vidAr > screenAr) vidAr / screenAr else 1.0

      if (abs(scaleX - lastAmbientScaleX) > 0.001 ||
          abs(scaleY - lastAmbientScaleY) > 0.001) {
        lastAmbientScaleX = scaleX
        lastAmbientScaleY = scaleY
        MPVLib.setPropertyDouble("video-scale-x", scaleX)
        MPVLib.setPropertyDouble("video-scale-y", scaleY)
      }

      val shaderCode = buildAmbientShader(
        sx = lastAmbientScaleX,
        sy = lastAmbientScaleY
      )

      val newFile = File(cacheDir, "ambient_${++ambientShaderSeq}.glsl")
      newFile.writeText(shaderCode)
      ambientShaderFile?.let { oldFile ->
        runCatching { MPVLib.command("change-list", "glsl-shaders", "remove", oldFile.absolutePath) }
        oldFile.delete()
      }
      MPVLib.command("change-list", "glsl-shaders", "append", newFile.absolutePath)
      ambientShaderFile = newFile
    }.onFailure { e ->
      Log.e(TAG, "Failed to update ambient stretch", e)
    }
  }

  fun disableAmbientShader() {
    ambientDebounceJob?.cancel()
    ambientShaderFile?.let { file ->
      runCatching { MPVLib.command("change-list", "glsl-shaders", "remove", file.absolutePath) }
      file.delete()
    }
    ambientShaderFile = null
    runCatching {
      MPVLib.setPropertyDouble("video-scale-x", 1.0)
      MPVLib.setPropertyDouble("video-scale-y", 1.0)
    }
  }

  fun cleanup() {
    ambientDebounceJob?.cancel()
    ambientShaderFile?.delete()
    ambientShaderFile = null
  }
}