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

/**
 * One mpv load can outlive its Activity. Only Main starts, edits or completes
 * the restore. Background saves can check whether a renderer read is premature.
 * No Activity, renderer or database job is retained across a handoff.
 */
internal class MpvZoomRestore {
  class Request(val generation: Long, val mediaId: String, val legacyId: String?)

  @Volatile private var pending: Request? = null
  private var settledGeneration = 0L
  private var settledId: String? = null

  fun begin(session: PlaybackSessionState, generation: Long, id: String, legacyId: String?): Request? {
    if (!session.hasActiveItem(generation, id)) return null
    if (generation == settledGeneration && id == settledId) return null
    return pendingFor(session) ?: Request(generation, id, legacyId).also { pending = it }
  }

  fun pendingFor(session: PlaybackSessionState): Request? =
    pending?.takeIf { session.hasActiveItem(it.generation, it.mediaId) }

  fun edited(session: PlaybackSessionState) {
    val id = session.currentItem?.stableId ?: return
    if (!session.hasActiveItem(session.generation, id)) return
    settle(session.generation, id)
  }

  fun finish(request: Request, session: PlaybackSessionState, ownsSession: Boolean, apply: () -> Unit) {
    if (!ownsSession || pendingFor(session) !== request) return
    apply()
    if (pending === request) settle(request.generation, request.mediaId)
  }

  private fun settle(generation: Long, id: String) {
    settledGeneration = generation
    settledId = id
    pending = null
  }
}

/** Serializes playback-state writes and prevents an older capture overwriting a newer one. */
internal object PlaybackStateSaveCoordinator {
  val zoomRestore = MpvZoomRestore()

  // Only the current MPV item needs a handoff. Readers verify both identity and generation.
  private val cropZoom = AtomicReference<ManualCropZoom?>()
  var manualCropZoom: ManualCropZoom?
    get() = cropZoom.get()
    set(value) = cropZoom.set(value)

  fun activeCropZoom(session: PlaybackSessionState, generation: Long, mediaId: String): ManualCropZoom? {
    if (!session.hasActiveItem(generation, mediaId)) return null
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
