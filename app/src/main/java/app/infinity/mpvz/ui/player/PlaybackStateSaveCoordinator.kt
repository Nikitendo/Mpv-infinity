/*
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 *
 * Copyright (c) 2026 ZHINFINITY. Mpv∞ Covered Code.
 * See LICENSE for terms.
 */
package app.infinity.mpvz.ui.player

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One mpv load can outlive its Activity. Only Main starts, edits or completes
 * the restore. Background saves can check whether a renderer read is premature.
 * No Activity, renderer or database job is retained across a handoff.
 */
internal class MpvFramingRestore {
  // Only an explicit renderer restart shares the shortcut with its successor.
  // The worker transfers the reference. Only Main reads or changes the flag.
  class Interpolation { var deferred = false }

  class Request(
    val generation: Long,
    val mediaId: String,
    val legacyId: String?,
    private val interpolation: Interpolation = Interpolation(),
  ) {
    var interpolationDeferred by interpolation::deferred

    fun sharesInterpolation(other: Request?) =
      other != null && mediaId == other.mediaId && interpolation === other.interpolation

    fun successor(generation: Long) = Request(generation, mediaId, legacyId, interpolation)
  }

  // The request identifies the load, not a particular Activity or a particular
  // revision of the user's choices. A zoom edit settles only zoom and vice versa.
  data class State(
    val request: Request,
    val started: Boolean = false,
    val zoomKnown: Boolean = false,
    val aspect: Pair<String, Float>? = null,
    // Keep an edit across a core replacement. Until replay, the new renderer's
    // zoom is not authoritative, even if the previous renderer knew the value.
    val zoomForRestart: Float? = null,
    val aspectForRestart: Pair<String, Float>? = null,
    val zoomRevision: Long = 0L,
  ) {
    val complete get() = zoomKnown && aspect != null
    val pending get() = started && !complete
  }

  private val stateRef = AtomicReference<State?>()
  private val current: State? get() = stateRef.get()

  fun stateFor(session: PlaybackSessionState): State? =
    current?.takeIf { session.hasActiveItem(it.request.generation, it.request.mediaId) }

  // A mode change captures both values together. READY only describes mpv,
  // not the asynchronous settings read. Service-only playback can have no read.
  fun canCapture(session: PlaybackSessionState): Boolean =
    session.readyForCrop && pendingFor(session) == null

  // A same-file renderer restart replays live settings instead of reading Room.
  // Publish both fields together, so a later edit cannot hide the other field.
  fun restoredAfterRestart(
    session: PlaybackSessionState,
    generation: Long,
    id: String,
    aspect: Pair<String, Float>,
    source: Request? = null,
  ) {
    if (!session.hasActiveItem(generation, id)) return
    val origin = source?.takeIf { it.mediaId == id && it.generation < generation }
    edit(session) {
      val request = origin?.successor(generation) ?: it.request
      State(request, started = true, zoomKnown = true, aspect = aspect)
    }
  }

  fun pendingFor(session: PlaybackSessionState): Request? =
    stateFor(session)?.takeIf { it.pending }?.request

  fun deferredFor(session: PlaybackSessionState): Request? =
    stateFor(session)?.request?.takeIf { it.interpolationDeferred }

  // A second tap can also arrive after confirmation, while the first job
  // is still releasing the core. Keep the latest choice for the next owner.
  fun queueInterpolation(session: PlaybackSessionState) {
    stateFor(session)?.request?.interpolationDeferred = true
  }

  // Same-item reentry invalidates the outgoing job's media request. It can
  // still own the renderer until cleanup finishes, so retry once it exits.
  suspend fun retryInterpolationOnReentry(
    request: Request,
    outgoing: Job?,
    currentSession: () -> PlaybackSessionState?,
    retry: () -> Unit,
  ) {
    val initial = currentSession() ?: return
    if (!request.sharesInterpolation((stateFor(initial) ?: reservedFor(initial))?.request)) return
    request.interpolationDeferred = true
    outgoing?.join()
    val session = currentSession() ?: return
    // A replacement may not have reached START_FILE yet. Its READY callback
    // consumes the shared flag later. An independent open never shares it.
    if (session.readyForCrop && request.sharesInterpolation(deferredFor(session))) retry()
  }

  // Service-only playback may have no database request. Give the live load an
  // identity too, without starting a lookup or treating temporary Fit as manual.
  fun restartSource(session: PlaybackSessionState, zoom: Float?, aspect: Pair<String, Float>?): State? {
    if (!session.readyForCrop) return null
    // A failed freeze must not leave a previously untracked renderer with
    // permanently unread settings. Only seed fields when no lookup was started.
    edit(session) {
      if (it.started) it else it.copy(
        zoomKnown = it.zoomKnown || zoom != null,
        zoomForRestart = it.zoomForRestart ?: zoom,
        aspect = it.aspect ?: aspect,
      )
    }
    return stateFor(session)
  }

  // Reserve every replacement before READY. Even a completed database read
  // belongs to the old renderer until the new owner has applied both fields.
  fun carryForRestart(
    source: State,
    generation: Long,
    mediaId: String,
    manualZoom: Float?,
    manualAspect: Pair<String, Float>? = source.aspect,
  ) {
    val request = source.request
    if (generation <= request.generation || mediaId != request.mediaId) return
    while (true) {
      val state = current ?: return
      val earlyEdit = state.request.generation == generation && state.request.mediaId == mediaId && !state.started
      if (state.request !== request && !earlyEdit) return
      val previous = if (earlyEdit) source else state
      // MPV's synchronous snapshot includes external changes. A gesture or a
      // completed lookup after that snapshot wins, even for a repeated value.
      val zoom = when {
        earlyEdit && state.zoomKnown -> state.zoomForRestart
        previous.zoomRevision != source.zoomRevision -> previous.zoomForRestart
        source.zoomKnown || !source.pending -> manualZoom?.takeIf { it.isFinite() } ?: source.zoomForRestart
        else -> previous.zoomForRestart
      }
      val aspect = when {
        previous.aspect != source.aspect -> previous.aspect
        source.pending -> previous.aspect ?: previous.aspectForRestart
        else -> manualAspect
      }
      val next = State(
        request.successor(generation), started = true,
        zoomKnown = earlyEdit && state.zoomKnown,
        aspect = state.aspect.takeIf { earlyEdit },
        aspectForRestart = aspect,
        zoomForRestart = zoom,
      )
      if (stateRef.compareAndSet(state, next)) return
    }
  }

  fun replay(session: PlaybackSessionState, applyAspect: (Pair<String, Float>) -> Unit, applyZoom: (Float) -> Unit) {
    val state = stateFor(session) ?: return
    val zoom = state.zoomForRestart.takeUnless { state.zoomKnown }
    val aspect = state.aspectForRestart.takeIf { state.aspect == null }
    if (zoom == null && aspect == null) return
    if (aspect != null) applyAspect(aspect)
    if (zoom != null) applyZoom(zoom)
    stateRef.compareAndSet(state, state.copy(
      zoomKnown = state.zoomKnown || zoom != null,
      zoomRevision = if (zoom == null) state.zoomRevision else state.zoomRevision + 1,
      aspect = state.aspect ?: aspect, aspectForRestart = null,
    ))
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
    if (pendingSession == null) return
    val pending = pendingFor(pendingSession) ?: return
    if (manualAspect != null) {
      aspectEdited(pendingSession, manualAspect)
    } else if (!pending.interpolationDeferred) {
      return
    }
    // Disabling crop can release interpolation even with no parked aspect.
    onFramingChanged()
  }

  fun begin(session: PlaybackSessionState, generation: Long, id: String, legacyId: String?): Request? {
    if (!session.hasActiveItem(generation, id)) return null
    edit(session) { previous ->
      if (previous.started) previous else previous.copy(request = Request(generation, id, legacyId), started = true)
    }
    return pendingFor(session)
  }

  // A gesture can arrive before FILE_LOADED is dispatched to the screen.
  private inline fun edit(session: PlaybackSessionState, change: (State) -> State) {
    val id = session.currentItem?.stableId ?: return
    if (!session.hasActiveItem(session.generation, id)) return
    while (true) {
      val previous = current
      if (previous != null && previous.request.generation > session.generation) return
      val state = previous?.takeIf { it.request.generation == session.generation && it.request.mediaId == id }
        ?: State(Request(session.generation, id, null))
      if (stateRef.compareAndSet(previous, change(state))) return
    }
  }

  // Between reservation and START_FILE only a carried replacement can
  // receive a pinch. Keep it for replay without making the renderer readable.
  fun reservedFor(session: PlaybackSessionState): State? = current?.takeIf {
    session.phase == PlaybackPhase.LOADING && session.activeGeneration != session.generation &&
      it.pending && it.request.generation == session.generation && it.request.mediaId == session.currentItem?.stableId
  }

  fun zoomEdited(session: PlaybackSessionState, zoom: Float? = null) {
    if (zoom != null) {
      while (true) {
        val reserved = reservedFor(session) ?: break
        val updated = reserved.copy(zoomForRestart = zoom, zoomRevision = reserved.zoomRevision + 1)
        if (stateRef.compareAndSet(reserved, updated)) return
      }
    }
    edit(session) {
      it.copy(zoomKnown = true, zoomForRestart = zoom ?: it.zoomForRestart, zoomRevision = it.zoomRevision + 1)
    }
  }

  fun aspectEdited(session: PlaybackSessionState, aspect: Pair<String, Float>) {
    edit(session) { it.copy(aspect = aspect, aspectForRestart = null) }
  }

  fun finish(
    request: Request,
    session: PlaybackSessionState,
    ownsSession: Boolean,
    restoreZoom: () -> Float,
    restoreAspect: () -> Pair<String, Float>,
  ) {
    if (!ownsSession) return
    val state = stateFor(session) ?: return
    if (!state.pending || state.request !== request) return
    val settled = if (state.zoomKnown) state else state.copy(
      zoomKnown = true, zoomForRestart = restoreZoom(), zoomRevision = state.zoomRevision + 1,
    )
    val aspect = state.aspect ?: restoreAspect()
    stateRef.compareAndSet(state, settled.copy(aspect = aspect))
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

  // A gesture that read the old session must not undo a completed carry.
  fun rememberManualCropZoom(value: ManualCropZoom) {
    while (true) {
      val saved = cropZoom.get()
      if (saved != null && saved.generation > value.generation) return
      if (cropZoom.compareAndSet(saved, value)) return
    }
  }

  fun activeCropZoom(session: PlaybackSessionState, generation: Long, mediaId: String): ManualCropZoom? {
    if (!session.hasActiveItem(generation, mediaId)) return null
    return matchingCropZoom(generation, mediaId, manualCropZoom)
  }

  // Called on the load worker before mpv can mark a same-item restart READY.
  // Never overwrite a newer handoff from the UI.
  fun carryManualCropZoom(previous: Long, generation: Long, mediaId: String) {
    if (generation <= previous) return
    while (true) {
      val saved = matchingCropZoom(previous, mediaId, manualCropZoom) ?: return
      if (cropZoom.compareAndSet(saved, saved.copy(generation = generation))) return
    }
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
