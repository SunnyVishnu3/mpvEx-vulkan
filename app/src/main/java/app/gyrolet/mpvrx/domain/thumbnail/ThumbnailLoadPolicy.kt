// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.domain.thumbnail

/** Thumbnails processed concurrently for lightweight decode/IO work, capped at 4 to limit heap pressure. */
internal fun thumbnailParallelism(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
