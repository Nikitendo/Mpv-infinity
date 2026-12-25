/*
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 * Copyright (c) 2026 ZHINFINITY. Mpv∞ Covered Code. See LICENSE for terms.
 */
package app.infinity.mpvz.ui.player

/** Exact live state, not the rounded database resume position or another queue item. */
internal data class MpvInterpolationRestartState(
  val mediaId: String,
  val sessionGeneration: Long,
  val positionSeconds: Double,
  val paused: Boolean,
  val tracks: Map<String, String>,
  val doubleProperties: Map<String, Double>,
  val stringProperties: Map<String, String>,
  val muted: Boolean,
  val externalSubtitles: List<String>,
)

// A new queue for the playing item can be published while the renderer
// restarts. Stop or navigation ends this permission, even on a round trip
// to the same stable ID. Only Main admits new requests.
internal class MpvRestartReentry(
  private val mediaId: String,
  private val initialRequest: Long,
  private val transport: Long,
) {
  @Volatile private var latestRequest = initialRequest

  fun admit(id: String, request: Long, currentTransport: Long): Boolean {
    if (mediaId != id || request != latestRequest || transport != currentTransport) return false
    latestRequest = request + 1
    return true
  }

  fun owns(request: Long, currentTransport: Long): Boolean =
    transport == currentTransport && request in initialRequest..latestRequest

  fun acceptsQueue(queue: PlaybackQueueState): Boolean =
    latestRequest != initialRequest && (!queue.hasItems || queue.currentItem?.stableId == mediaId)
}

/**
 * Scoped to the user-authorized MPV interpolation shortcuts. Native never uses this transaction.
 * Core reconfiguration and load must be one non-suspending owner-checked commit in the host;
 * every asynchronous boundary is followed by another media/owner/generation check.
 */
internal object MpvInterpolationRestartTransaction {
  interface Host {
    fun isCurrent(state: MpvInterpolationRestartState): Boolean
    suspend fun freeze(state: MpvInterpolationRestartState): Boolean
    suspend fun reconfigureAndLoad(state: MpvInterpolationRestartState): Long?
    suspend fun awaitAndRestore(state: MpvInterpolationRestartState, generation: Long): Boolean
  }

  suspend fun run(state: MpvInterpolationRestartState, host: Host, onApplied: () -> Unit = {}): Boolean {
    if (!state.positionSeconds.isFinite() || state.positionSeconds < 0.0 ||
      state.mediaId.isBlank() || state.sessionGeneration <= 0L || !host.isCurrent(state)) return false
    if (!host.freeze(state) || !host.isCurrent(state)) return false
    val generation = host.reconfigureAndLoad(state) ?: return false
    if (!host.isCurrent(state)) return false
    if (!host.awaitAndRestore(state, generation) || !host.isCurrent(state)) return false
    onApplied()
    return true
  }
}
