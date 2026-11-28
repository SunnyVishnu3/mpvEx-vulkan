/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.gyrolet.mpvrx.domain.thumbnail

import android.content.Context
import android.graphics.Bitmap
import app.gyrolet.mpvrx.ui.player.PlaybackPhase
import app.gyrolet.mpvrx.ui.player.PlaybackSession
import `is`.xyz.mpv.FastThumbnails
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import java.util.concurrent.Semaphore as BlockingSemaphore

/**
 * Coordinates all native FFmpeg / libmpv thumbnail JNI calls across the process.
 *
 * `libplayer.so`'s `grab_thumbnail_fast_impl` opens a software FFmpeg decoder (`thread_count = 8`)
 * and initializes cached JNI method IDs (`init_methods_cache`) without an internal mutex. Unbounded
 * calls from `Dispatchers.Default` / `Dispatchers.IO` during active `CodecLooper` playback can
 * saturate the thread pool, race `init_methods_cache` / `clearThumbnailCache`, and trigger Scudo
 * allocator corruption.
 *
 * This coordinator enforces:
 * 1. Serialized one-time initialization & cache clears under a [ReentrantReadWriteLock] write lock.
 * 2. Offloading blocking native decode work to a bounded `Dispatchers.IO` dispatcher.
 * 3. Tight concurrency limits: at most 1 native thumbnail decode while media playback is active,
 *    and at most [MAX_IDLE_CONCURRENCY] when the player is idle.
 */
object NativeThumbnailCoordinator {
  private const val MAX_IDLE_CONCURRENCY = 2

  @OptIn(ExperimentalCoroutinesApi::class)
  private val nativeDispatcher = Dispatchers.IO.limitedParallelism(MAX_IDLE_CONCURRENCY)

  private val lifecycleLock = ReentrantReadWriteLock()
  private val asyncIdleGate = Semaphore(MAX_IDLE_CONCURRENCY)
  private val asyncPlaybackGate = Semaphore(1)
  private val blockingIdleGate = BlockingSemaphore(MAX_IDLE_CONCURRENCY)
  private val blockingPlaybackGate = BlockingSemaphore(1)

  @Volatile private var appContext: Context? = null

  @Volatile private var initialized = false

  fun initialize(context: Context) {
    val application = context.applicationContext
    appContext = application
    if (initialized && FastThumbnails.isInitialized()) return
    lifecycleLock.write {
      appContext = application
      if (!FastThumbnails.isInitialized()) {
        FastThumbnails.initialize(application)
      }
      initialized = true
    }
  }

  /**
   * Registers the JVM / application context for active-player fast thumbnails without racing any
   * in-flight native thumbnail decode. Must NOT be invoked while holding [PlaybackSession]'s
   * native lock if another caller could nest the reverse order.
   */
  fun registerPlaybackJavaVM(context: Context) {
    val application = context.applicationContext
    lifecycleLock.write {
      appContext = application
      MPVLib.setThumbnailJavaVM(application)
      initialized = true
    }
  }

  suspend fun clearCache() {
    withContext(nativeDispatcher) {
      lifecycleLock.write {
        if (FastThumbnails.isInitialized()) {
          FastThumbnails.clearCache()
        }
      }
    }
  }

  suspend fun generateAsync(
    path: String,
    positionSeconds: Double = 0.0,
    dimension: Int,
    useHwDec: Boolean = false,
  ): Bitmap? {
    ensureInitialized()
    return withContext(nativeDispatcher) {
      if (isPlaybackActive()) {
        asyncPlaybackGate.withPermit {
          asyncIdleGate.withPermit {
            lifecycleLock.read {
              FastThumbnails.generate(path, positionSeconds, dimension, useHwDec)
            }
          }
        }
      } else {
        asyncIdleGate.withPermit {
          lifecycleLock.read {
            FastThumbnails.generate(path, positionSeconds, dimension, useHwDec)
          }
        }
      }
    }
  }

  fun grabThumbnailFastBlocking(
    path: String,
    positionSeconds: Double = 0.0,
    dimension: Int,
    useHwDec: Boolean = true,
  ): Bitmap? {
    ensureInitialized()
    val throttleForPlayback = isPlaybackActive()
    if (throttleForPlayback) {
      blockingPlaybackGate.acquire()
    }
    blockingIdleGate.acquire()
    return try {
      lifecycleLock.read {
        MPVLib.grabThumbnailFast(path, positionSeconds, dimension, useHwDec)
      }
    } finally {
      blockingIdleGate.release()
      if (throttleForPlayback) {
        blockingPlaybackGate.release()
      }
    }
  }

  private fun ensureInitialized() {
    if (initialized && FastThumbnails.isInitialized()) return
    val context = appContext ?: return
    initialize(context)
  }

  private fun isPlaybackActive(): Boolean =
    when (PlaybackSession.state.value.phase) {
      PlaybackPhase.INITIALIZING,
      PlaybackPhase.LOADING,
      PlaybackPhase.READY,
      PlaybackPhase.BACKGROUND,
      -> true
      else -> false
    }
}
