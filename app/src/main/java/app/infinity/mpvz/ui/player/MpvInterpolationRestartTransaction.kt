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

  @Volatile private var admittedUri: String? = null
  @Volatile private var localAlias: String? = null
  val reopened: Boolean get() = latestRequest != initialRequest

  fun admit(
    id: String, request: Long, currentTransport: Long,
    uri: String? = null, selectedUri: String? = null,
  ): Boolean {
    if (selectedUri != null && selectedUri != uri) return false
    if (mediaId != id || request != latestRequest || transport != currentTransport) return false
    localAlias = null
    admittedUri = uri
    latestRequest = request + 1
    return true
  }

  fun owns(request: Long, currentTransport: Long): Boolean =
    transport == currentTransport && request in initialRequest..latestRequest

  // Only paths already resolved by the current playlist loader, never a provider lookup on Main.
  fun resolvedPath(path: String?) {
    if (reopened && path != null && path.startsWith('/')) localAlias = PlaybackIdentity.forLocalPath(path)
  }

  fun acceptsQueue(queue: PlaybackQueueState): Boolean {
    if (!reopened || !queue.hasItems) return reopened
    val current = queue.currentItem ?: return false
    // A provider URI may acquire a local-path stableId when building the queue.
    return current.stableId == mediaId || current.stableId == localAlias ||
      (current.originalUri == admittedUri && current.torrentFileIndex == null && current.networkSource == null)
  }

  fun needsRecovery(request: Long, revision: Long, session: PlaybackSessionState, expected: Long): Boolean =
    reopened && request == latestRequest && revision == transport && session.generation == expected &&
      session.phase in setOf(PlaybackPhase.ERROR, PlaybackPhase.IDLE, PlaybackPhase.LOADING, PlaybackPhase.UNINITIALIZED)
}

// Service commands during teardown select against a private cursor. The public
// queue stays on the playing item until the Activity can actually load the target.
internal class MpvPendingNavigation {
  @Volatile private var pending: PlaybackQueueState? = null

  fun clear() { pending = null }

  fun stage(queue: PlaybackQueueState, select: (PlaybackQueueState) -> PlaybackQueueState?) {
    val cursor = target(queue)?.let { PlaybackQueueReducer.select(queue, it) } ?: queue
    select(cursor)?.let { pending = it }
  }

  fun target(queue: PlaybackQueueState): Int? {
    val selected = pending ?: return null
    val item = selected.currentItem ?: return null
    return selected.currentIndex.takeIf { queue.items.getOrNull(it)?.stableId == item.stableId }
  }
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
