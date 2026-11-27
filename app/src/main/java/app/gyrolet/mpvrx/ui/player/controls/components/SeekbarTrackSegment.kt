/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.player.controls.components

internal data class SeekbarTrackSegment(
  val start: Float,
  val end: Float,
)

/**
 * Reusable scratch buffers for [seekbarTrackSegments] so per-frame Canvas redraws never allocate
 * temporary gap lists, Pairs, or sorting arrays.
 */
internal class SeekbarSegmentScratch {
  private val segments = ArrayList<SeekbarTrackSegment>(16)
  private var gapStarts = FloatArray(16)
  private var gapEnds = FloatArray(16)
  private var gapCount = 0

  fun clearGaps() {
    gapCount = 0
  }

  fun addGap(start: Float, end: Float) {
    if (gapCount == gapStarts.size) {
      val nextCap = gapStarts.size * 2
      gapStarts = gapStarts.copyOf(nextCap)
      gapEnds = gapEnds.copyOf(nextCap)
    }
    gapStarts[gapCount] = start
    gapEnds[gapCount] = end
    gapCount++
  }

  fun buildSegments(trackWidth: Float): List<SeekbarTrackSegment> {
    segments.clear()
    if (trackWidth <= 0f) return segments
    for (i in 1 until gapCount) {
      val s = gapStarts[i]
      val e = gapEnds[i]
      var j = i - 1
      while (j >= 0 && gapStarts[j] > s) {
        gapStarts[j + 1] = gapStarts[j]
        gapEnds[j + 1] = gapEnds[j]
        j--
      }
      gapStarts[j + 1] = s
      gapEnds[j + 1] = e
    }
    var cursor = 0f
    for (i in 0 until gapCount) {
      val gapStart = gapStarts[i]
      val gapEnd = gapEnds[i]
      if (gapStart > cursor) {
        segments.add(SeekbarTrackSegment(cursor, gapStart))
      }
      if (gapEnd > cursor) {
        cursor = gapEnd
      }
    }
    if (cursor < trackWidth) {
      segments.add(SeekbarTrackSegment(cursor, trackWidth))
    }
    return segments
  }
}

/**
 * Splits a track around chapter boundaries and an optional extra gap using reusable [scratch]
 * buffers to avoid per-frame allocations inside seekbar Canvas draw blocks.
 */
internal fun seekbarTrackSegments(
  scratch: SeekbarSegmentScratch,
  chapterStarts: List<Float>,
  duration: Float,
  trackWidth: Float,
  chapterGapHalf: Float,
  extraGapStart: Float = Float.NaN,
  extraGapEnd: Float = Float.NaN,
): List<SeekbarTrackSegment> {
  if (trackWidth <= 0f) {
    scratch.clearGaps()
    return scratch.buildSegments(0f)
  }

  scratch.clearGaps()
  if (duration > 0f) {
    for (i in chapterStarts.indices) {
      val chapterStart = chapterStarts[i]
      if (!chapterStart.isFinite()) continue
      val center = (chapterStart / duration).coerceIn(0f, 1f) * trackWidth
      if (center > chapterGapHalf && center < trackWidth - chapterGapHalf) {
        scratch.addGap(center - chapterGapHalf, center + chapterGapHalf)
      }
    }
  }
  if (extraGapStart.isFinite() && extraGapEnd.isFinite()) {
    val safeStart = extraGapStart.coerceIn(0f, trackWidth)
    val safeEnd = extraGapEnd.coerceIn(0f, trackWidth)
    if (safeEnd > safeStart) {
      scratch.addGap(safeStart, safeEnd)
    }
  }
  return scratch.buildSegments(trackWidth)
}
