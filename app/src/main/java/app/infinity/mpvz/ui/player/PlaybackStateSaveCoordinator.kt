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
internal class MpvFramingRestore {
  class Request(val generation: Long, val mediaId: String, val legacyId: String?) {
    // Main only. A replacement screen can resume the shortcut for this exact load.
    var interpolationDeferred = false
  }

  // The request identifies the load, not a particular Activity or a particular
  // revision of the user's choices. A zoom edit settles only zoom and vice versa.
  data class State(
    val request: Request,
    val started: Boolean = false,
    val zoomKnown: Boolean = false,
    val aspect: Pair<String, Float>? = null,
  ) {
    val complete get() = zoomKnown && aspect != null
    val pending get() = started && !complete
  }

  private val stateRef = AtomicReference<State?>()
  private var current: State?
    get() = stateRef.get()
    set(value) = stateRef.set(value)

  fun stateFor(session: PlaybackSessionState): State? =
    current?.takeIf { session.hasActiveItem(it.request.generation, it.request.mediaId) }

  // A mode change captures both values together. READY only describes mpv,
  // not the asynchronous settings read. Service-only playback can have no read.
  fun canCapture(session: PlaybackSessionState): Boolean =
    session.readyForCrop && pendingFor(session) == null

  // A same-file renderer restart replays live settings instead of reading Room.
  // Publish both fields together, so a later edit cannot hide the other field.
  fun restoredAfterRestart(session: PlaybackSessionState, generation: Long, id: String, aspect: Pair<String, Float>) {
    if (!session.hasActiveItem(generation, id)) return
    current = State(Request(generation, id, null), started = true, zoomKnown = true, aspect = aspect)
  }

  fun pendingFor(session: PlaybackSessionState): Request? =
    stateFor(session)?.takeIf { it.pending }?.request

  fun deferredFor(session: PlaybackSessionState): Request? =
    stateFor(session)?.request?.takeIf { it.interpolationDeferred }

  // Only a failed lookup with crop off can use live renderer geometry.
  // A slow read or a parked crop transform still needs the original settings.
  fun mustWaitForFraming(session: PlaybackSessionState, failed: Request?, cropActive: Boolean): Boolean {
    val pending = pendingFor(session) ?: return false
    return cropActive || pending !== failed
  }

  // The load worker reserves the replacement generation before FILE_LOADED.
  // Keep unknown fields protected from saves until the new owner retries the read.
  fun carryFailedRead(failed: Request, generation: Long, mediaId: String) {
    val state = current ?: return
    if (state.request !== failed || !state.pending || generation <= failed.generation || mediaId != failed.mediaId) return
    stateRef.compareAndSet(state, state.copy(request = Request(generation, mediaId, failed.legacyId)))
  }

  fun restoreAfterCropDisabled(
    pendingSession: PlaybackSessionState?,
    manualAspect: Pair<String, Float>?,
    restoreZoom: () -> Unit,
    restoreAspect: (Pair<String, Float>?) -> Unit,
    onFramingChanged: () -> Unit,
  ) {
    restoreZoom()
    restoreAspect(manualAspect)
    if (manualAspect == null || pendingSession == null || pendingFor(pendingSession) == null) return
    aspectEdited(pendingSession, manualAspect)
    onFramingChanged()
  }

  fun begin(session: PlaybackSessionState, generation: Long, id: String, legacyId: String?): Request? {
    if (!session.hasActiveItem(generation, id)) return null
    val previous = stateFor(session)
    if (previous?.started != true) {
      current = State(Request(generation, id, legacyId), started = true,
        zoomKnown = previous?.zoomKnown == true, aspect = previous?.aspect)
    }
    return pendingFor(session)
  }

  // A gesture can arrive before FILE_LOADED is dispatched to the screen.
  private fun forEdit(session: PlaybackSessionState): State? {
    val id = session.currentItem?.stableId ?: return null
    if (!session.hasActiveItem(session.generation, id)) return null
    return stateFor(session) ?: State(Request(session.generation, id, null))
  }

  fun zoomEdited(session: PlaybackSessionState) {
    val state = forEdit(session) ?: return
    if (!state.zoomKnown) current = state.copy(zoomKnown = true)
  }

  fun aspectEdited(session: PlaybackSessionState, aspect: Pair<String, Float>) {
    val state = forEdit(session) ?: return
    current = state.copy(aspect = aspect)
  }

  fun finish(
    request: Request,
    session: PlaybackSessionState,
    ownsSession: Boolean,
    restoreZoom: () -> Unit,
    restoreAspect: () -> Pair<String, Float>,
  ) {
    if (!ownsSession) return
    val state = stateFor(session) ?: return
    if (!state.pending || state.request !== request) return
    if (!state.zoomKnown) restoreZoom()
    val aspect = state.aspect ?: restoreAspect()
    if (current === state) current = state.copy(zoomKnown = true, aspect = aspect)
  }
}

/** Serializes playback-state writes and prevents an older capture overwriting a newer one. */
internal object PlaybackStateSaveCoordinator {
  val framingRestore = MpvFramingRestore()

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
