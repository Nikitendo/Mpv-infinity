/*
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 *
 * Copyright (c) 2026 ZHINFINITY. Mpv∞ Covered Code.
 * See LICENSE for terms.
 */
package app.infinity.mpvz.ui.player

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes playback-state writes and prevents an older capture overwriting a newer one. */
internal object PlaybackStateSaveCoordinator {
  // Only the current MPV item needs a handoff. Readers verify both identity and generation.
  private val cropZoom = AtomicReference<ManualCropZoom?>()
  var manualCropZoom: ManualCropZoom?
    get() = cropZoom.get()
    set(value) = cropZoom.set(value)

  fun activeCropZoom(session: PlaybackSessionState, generation: Long, mediaId: String): ManualCropZoom? {
    if (generation != session.activeGeneration || generation != session.generation ||
      session.currentItem?.stableId != mediaId
    ) return null
    return matchingCropZoom(generation, mediaId, manualCropZoom)
  }

  // Called on the load worker before mpv can mark a same-item restart READY.
  // Never overwrite a newer handoff from the UI.
  fun carryManualCropZoom(previous: Long, generation: Long, mediaId: String) {
    if (generation <= previous) return
    val saved = matchingCropZoom(previous, mediaId, manualCropZoom) ?: return
    cropZoom.compareAndSet(saved, saved.copy(generation = generation))
  }

  private val sequence = AtomicLong(0L)
  private val mutex = Mutex()
  private val latestSequences = mutableMapOf<String, Long>()

  fun nextSequence(): Long = sequence.incrementAndGet()

  suspend fun persistIfNewest(
    mediaIdentifier: String,
    sequence: Long,
    write: suspend () -> Unit,
  ): Boolean = mutex.withLock {
    val latest = latestSequences[mediaIdentifier]
    if (latest != null && sequence < latest) return@withLock false
    latestSequences[mediaIdentifier] = sequence
    write()
    true
  }
}
