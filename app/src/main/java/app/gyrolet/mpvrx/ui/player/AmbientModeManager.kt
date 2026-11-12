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
     * Builds an ultra-clean, high-efficiency YouTube 2 ambient GLSL shader
     * incorporating the best design aspects of fx_ambient Cinema mode.
     *
     * Features:
     * - Single-pass //!HOOK OUTPUT (guaranteed 100% mpv/libplacebo compatibility).
     * - Exact video restoration (zero distortion or stretching of the actual video).
     * - Cinema enlarged-backdrop projection: the whole picture is enlarged and dissolved
     *   behind the frame so all bars receive rich, balanced ambient light.
     * - Bar-geometry-normalized falloff (from fx_ambient barGeom): dn = d / (thick * 1.15).
     *   Ensures the ambient light smoothly fades to true black before reaching the display bezel.
     * - Screen-space Interleaved Gradient Noise (IGN) jittered Poisson disk sampling (8 taps).
     * - Progressive diffusion: blur radius expands with bar depth (matching bspline behavior).
     * - fx_common vibrance (saturates about luma) + rolloff (compresses highlights so white
     *   scenes never blow out the ambient bars into harsh white slabs).
     * - fx_ambient Cinema fade curve: pow(1.0 - smoothstep(0.0, 1.0, dn), 1.15) * intensity.
     * - Amplitude-scaled IGN dither: dissolves 8-bit color banding while ensuring pure black stays black.
     */
    fun buildAmbientShader(
      sx: Double,
      sy: Double,
      cx: Double = 0.5,
      cy: Double = 0.5,
      samples: Int = 8,
      satBoost: Float = 1.08f,
      intensity: Float = 0.65f,
      fadeCurve: Float = 1.15f,
    ): String {
      val glslSx = glslFloat(sx)
      val glslSy = glslFloat(sy)
      val glslCx = glslFloat(cx)
      val glslCy = glslFloat(cy)
      val glslSatBoost = glslFloat(satBoost.toDouble())
      val glslIntensity = glslFloat(intensity.toDouble())
      val glslFadeCurve = glslFloat(fadeCurve.toDouble())
      val glslAspectScale = glslFloat(sx / sy)

      return """
//!HOOK OUTPUT
//!BIND HOOKED
//!DESC YouTube 2 (Cinema-Enhanced Ambient Field)

#define SCALE_X      $glslSx
#define SCALE_Y      $glslSy
#define CENTER_X     $glslCx
#define CENTER_Y     $glslCy
#define SAT_BOOST    $glslSatBoost
#define INTENSITY    $glslIntensity
#define FADE_CURVE   $glslFadeCurve
#define ASPECT_RATIO $glslAspectScale

// 8-tap Golden Angle Poisson disk offsets
const vec2 POISSON_TAPS[8] = vec2[8](
    vec2( 0.0000000,  0.2500000),
    vec2(-0.3069150, -0.3218900),
    vec2( 0.5487770,  0.1172820),
    vec2(-0.4633710,  0.4906560),
    vec2( 0.0898550, -0.7445980),
    vec2( 0.5186070,  0.6481130),
    vec2(-0.8931130, -0.1994680),
    vec2( 0.7712490, -0.6062750)
);

// Interleaved Gradient Noise for screen-space jitter and debanding
highp float ign(highp vec2 p) {
    highp vec3 magic = vec3(0.06711056, 0.00583715, 52.9829189);
    return fract(magic.z * fract(dot(p, magic.xy)));
}

// BT.709 Luminance
highp float luma(highp vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Vibrance from fx_common.glsl: saturates relative to pixel luma
highp vec3 vibrance(highp vec3 c, highp float k) {
    highp float l = luma(c);
    return max(vec3(l) + (c - vec3(l)) * k, vec3(0.0));
}

// Highlight roll-off from fx_common.glsl: prevents bright slabs
highp vec3 rolloff(highp vec3 c, highp float k) {
    return c * (1.0 / (1.0 + k * luma(c)));
}

// Amplitude-scaled dither from fx_common.glsl: dissolves 8-bit banding
highp vec3 ditherOut(highp vec3 c, highp vec2 p) {
    highp float amp = clamp(max(c.r, max(c.g, c.b)) * 255.0, 0.0, 1.0);
    return c + (ign(p) - 0.5) * (amp / 255.0);
}

vec4 hook() {
    highp vec2 uv = HOOKED_pos;
    highp vec2 video_uv = (uv - vec2(CENTER_X, CENTER_Y)) * vec2(SCALE_X, SCALE_Y) + 0.5;

    highp vec2 half_texel = vec2(0.5) / HOOKED_size;
    highp vec2 safe_min   = half_texel;
    highp vec2 safe_max   = vec2(1.0) - half_texel;

    // Inside video bounds: restore and return video pixel with pristine quality
    if (video_uv.x >= 0.0 && video_uv.x <= 1.0 &&
        video_uv.y >= 0.0 && video_uv.y <= 1.0) {
        return HOOKED_tex(clamp(video_uv, safe_min, safe_max));
    }

    // --- Bar Geometry (from fx_ambient barGeom) ---
    highp float bx = max((video_uv.x < 0.0 ? CENTER_X : 1.0 - CENTER_X) * SCALE_X - 0.5, 0.001);
    highp float by = max((video_uv.y < 0.0 ? CENTER_Y : 1.0 - CENTER_Y) * SCALE_Y - 0.5, 0.001);
    highp float dx = max(max(-video_uv.x, video_uv.x - 1.0), 0.0);
    highp float dy = max(max(-video_uv.y, video_uv.y - 1.0), 0.0);
    highp float d = length(vec2(dx, dy));
    highp float thick = max(max(bx, by), 0.05);

    // Normalized bar depth (0 at video border, 1 at visual falloff edge)
    highp float dn = d / (thick * 1.15);
    if (dn >= 1.0) {
        return vec4(0.0, 0.0, 0.0, 1.0);
    }

    // --- Cinema Backdrop Projection (from fx_ambient cinema) ---
    // Enlarges the whole frame behind the viewport so the backdrop smoothly wraps around the picture
    const highp float cinema_scale = 1.25;
    highp vec2 cinema_uv = clamp((video_uv - vec2(0.5)) / cinema_scale + vec2(0.5), safe_min, safe_max);

    // IGN Jitter for rotating the Poisson sampling disk
    highp float jitter = ign(uv * HOOKED_size) * 6.2831853;
    highp float j_cos = cos(jitter);
    highp float j_sin = sin(jitter);

    // Aspect-correction so sampling disk stays circular in screen space
    highp float aspect_x = (HOOKED_size.y / HOOKED_size.x) * ASPECT_RATIO;

    // Blur radius expands with depth into the bar (progressive diffusion like B-spline)
    highp float sdn = smoothstep(0.0, 1.0, dn);
    highp float blur_r = mix(0.03, 0.14, sdn);

    // Multi-tap Poisson accumulation
    highp vec3 acc = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        vec2 t = POISSON_TAPS[i] * blur_r;
        vec2 rot_offset = vec2(
            (t.x * j_cos - t.y * j_sin) * aspect_x,
            t.x * j_sin + t.y * j_cos
        );
        highp vec2 tap_pos = clamp(cinema_uv + rot_offset, safe_min, safe_max);
        acc += HOOKED_tex(tap_pos).rgb;
    }
    highp vec3 col = acc * 0.125;

    // Color grading from fx_ambient: vibrance saturation + highlight rolloff
    col = rolloff(vibrance(col, SAT_BOOST), 0.55);

    // fx_ambient Cinema fade curve: soft falloff into the bar depth
    highp float fade = pow(max(1.0 - sdn, 0.0), FADE_CURVE) * INTENSITY;
    highp vec3 ambient_rgb = col * fade;

    // Debanding dither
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

    playerPreferences.isAmbientEnabled.set(_isAmbientEnabled.value)
    if (_isAmbientEnabled.value) {
      lastAmbientScaleX = -1.0
      updateAmbientStretch()
      onShowText("Ambience Mode: ON")
    } else {
      disableAmbientShader()
      onShowText("Ambience Mode: OFF")
    }
  }

  fun onOrientationChanged(isPortrait: Boolean) {
    if (_isAmbientEnabled.value) {
      lastAmbientScaleX = -1.0
      lastAmbientScaleY = -1.0
      ambientDebounceJob?.cancel()
      ambientDebounceJob = scope.launch {
        delay(200)
        updateAmbientStretch()
      }
    }
  }

  fun resetAmbientMode() {
    if (!_isAmbientEnabled.value) return
    disableAmbientShader()
    lastAmbientScaleX = -1.0
    lastAmbientScaleY = -1.0
  }

  fun restartAmbientIfActive() {
    if (!_isAmbientEnabled.value) return
    ambientShaderFile?.delete()
    ambientShaderFile = null
    lastAmbientScaleX = -1.0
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