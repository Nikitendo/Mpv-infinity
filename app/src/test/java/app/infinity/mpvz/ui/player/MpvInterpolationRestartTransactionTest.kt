/* SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0 */
package app.infinity.mpvz.ui.player

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MpvInterpolationRestartTransactionTest {
  private fun snapshot(paused: Boolean = false) = MpvInterpolationRestartState(
    mediaId = "media:current-not-next",
    sessionGeneration = 7L,
    positionSeconds = 123.456789,
    paused = paused,
    tracks = mapOf("aid" to "selected:Japanese", "sid" to "disabled", "secondary-sid" to "selected:external"),
    doubleProperties = mapOf("speed" to 1.25, "audio-delay" to 0.2, "video-zoom" to 0.4),
    stringProperties = mapOf("video-aspect-override" to "1.777777", "ab-loop-a" to "120"),
    muted = true,
    externalSubtitles = listOf("content://subtitles/selected.srt"),
  )

  private class Host : MpvInterpolationRestartTransaction.Host {
    val calls = mutableListOf<String>()
    var current = true
    var currentGeneration = 7L
    var committedGeneration: Long? = null
    var freezeAcknowledged = true
    var restoreAcknowledged = true
    var returnedGeneration: Long? = 42L
    var stateAfterLoad: MpvInterpolationRestartState? = null
    var restoredState: MpvInterpolationRestartState? = null
    var onFreeze: () -> Unit = {}
    var onLoad: () -> Unit = {}
    var onRestore: () -> Unit = {}
    var actualConfiguration = "old"
    var requestedConfiguration = "interpolation=yes,target-fps=120"
    override fun isCurrent(state: MpvInterpolationRestartState) = current &&
      currentGeneration == (committedGeneration ?: state.sessionGeneration)
    override suspend fun freeze(state: MpvInterpolationRestartState): Boolean {
      calls += "freeze"
      onFreeze()
      return freezeAcknowledged
    }
    override suspend fun reconfigureAndLoad(state: MpvInterpolationRestartState): Long? {
      calls += "configure-and-load"
      stateAfterLoad = state
      actualConfiguration = requestedConfiguration
      committedGeneration = returnedGeneration
      returnedGeneration?.let { currentGeneration = it }
      onLoad()
      return returnedGeneration
    }
    override suspend fun awaitAndRestore(state: MpvInterpolationRestartState, generation: Long): Boolean {
      assertEquals(42L, generation)
      calls += "await-ready-and-restore"
      restoredState = state
      onRestore()
      return restoreAcknowledged
    }
  }

  @Test fun enabledAndTargetFpsAffectNewConfigurationBeforeSuccess() = runBlocking {
    val host = Host()
    assertTrue(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertEquals("interpolation=yes,target-fps=120", host.actualConfiguration)
    assertEquals(listOf("freeze", "configure-and-load", "await-ready-and-restore"), host.calls)
    host.requestedConfiguration = "interpolation=no,target-fps=60"
    assertTrue(MpvInterpolationRestartTransaction.run(snapshot().copy(sessionGeneration = 42L), host))
    assertEquals("interpolation=no,target-fps=60", host.actualConfiguration)
  }
  @Test fun exactLivePositionPlayingStateAndTracksSurviveWithoutRounding() = runBlocking {
    val before = snapshot(paused = false)
    val host = Host()
    assertTrue(MpvInterpolationRestartTransaction.run(before, host))
    assertEquals(123.456789, host.restoredState!!.positionSeconds, 0.0)
    assertFalse(host.restoredState!!.paused)
    assertEquals(before.tracks, host.restoredState!!.tracks)
    assertEquals(before.doubleProperties, host.restoredState!!.doubleProperties)
    assertEquals(before.externalSubtitles, host.restoredState!!.externalSubtitles)
  }
  @Test fun pausedPlaybackStaysPausedAndPreservesMuteAspectLoopsAndSubtitlesOff() = runBlocking {
    val before = snapshot(paused = true)
    val host = Host()
    assertTrue(MpvInterpolationRestartTransaction.run(before, host))
    assertTrue(host.restoredState!!.paused)
    assertTrue(host.restoredState!!.muted)
    assertEquals(before.stringProperties, host.restoredState!!.stringProperties)
    assertEquals("disabled", host.restoredState!!.tracks["sid"])
    assertEquals(before, host.stateAfterLoad)
  }
  @Test fun ownerOrMediaChangedBeforeRequestCannotTouchCore() = runBlocking {
    val host = Host().apply { current = false }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertTrue(host.calls.isEmpty())
  }
  @Test fun ownershipLossDuringFreezeLeavesTheShortcutForTheSameLiveLoad() = runBlocking {
    val video = snapshot()
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, video.sessionGeneration, video.mediaId, null))
    request.interpolationDeferred = true
    val outgoing = Host().apply { onFreeze = { current = false } }
    val applied = { request.interpolationDeferred = false }
    assertFalse(MpvInterpolationRestartTransaction.run(video, outgoing, applied))
    val successor = session.copy(phase = PlaybackPhase.BACKGROUND)
    assertSame(request, restore.deferredFor(successor))
    assertTrue(MpvInterpolationRestartTransaction.run(video, Host(), applied))
    assertNull(restore.deferredFor(successor))
  }

  @Test fun replacementKeepsTheShortcutUntilConfirmedAndNeverSharesItWithAReopen() = runBlocking {
    val video = snapshot()
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    val next = session.copy(generation = 42L, activeGeneration = 42L)
    for (confirmed in listOf(false, true)) for (pending in listOf(false, true)) {
      val restore = MpvFramingRestore()
      val request = checkNotNull(restore.begin(session, video.sessionGeneration, video.mediaId, null))
      request.interpolationDeferred = true
      val source = checkNotNull(restore.stateFor(session))
      val host = Host().apply {
        restoreAcknowledged = confirmed
        onLoad = {
          restore.carryForRestart(source, 42L, video.mediaId, 0f)
          assertNotNull(restore.deferredFor(next))
        }
        onRestore = {
          if (!pending) restore.restoredAfterRestart(next, 42L, video.mediaId, "Fit" to -1f, request)
          assertNotNull(restore.deferredFor(next))
        }
      }
      val result = MpvInterpolationRestartTransaction.run(video, host) { request.interpolationDeferred = false }
      assertEquals(confirmed, result)
      assertEquals(!confirmed, restore.deferredFor(next) != null)
      val reopened = next.copy(generation = 43L, activeGeneration = 43L)
      val fresh = checkNotNull(restore.begin(reopened, 43L, video.mediaId, null))
      assertNull(restore.deferredFor(reopened))
      fresh.interpolationDeferred = true
      request.interpolationDeferred = false
      assertSame(fresh, restore.deferredFor(reopened))
    }
  }

  @Test fun secondShortcutSurvivesAnInterruptedReloadAndLateCleanup() = runBlocking {
    val video = snapshot()
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    val next = session.copy(generation = 42L, activeGeneration = 42L)
    val restore = MpvFramingRestore()
    val source = checkNotNull(restore.restartSource(session, 0.4f, "Fit" to -1f))
    source.request.interpolationDeferred = true
    val host = Host().apply {
      onLoad = { restore.carryForRestart(source, 42L, video.mediaId, 0.4f) }
      onRestore = {
        requestedConfiguration = "interpolation=no"
        restore.queueInterpolation(next)
        current = false
      }
    }
    assertFalse(MpvInterpolationRestartTransaction.run(video, host) { fail("lost ownership") })
    assertNotEquals(host.actualConfiguration, host.requestedConfiguration)
    assertNotNull(restore.deferredFor(next))
    source.request.interpolationDeferred = false
    restore.queueInterpolation(next)
    assertNotNull(restore.deferredFor(next))
    assertNull(restore.deferredFor(next.copy(generation = 43L, activeGeneration = 43L)))
  }

  @Test fun sameItemReentryRetriesOnlyTheStillPendingShortcutAfterCleanup() = runBlocking {
    val video = snapshot()
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, video.sessionGeneration, video.mediaId, null))
    suspend fun reenter(duringCleanup: () -> PlaybackSessionState?): Int {
      val outgoing = Job()
      var current: PlaybackSessionState? = session
      var retries = 0
      request.interpolationDeferred = false // beginMediaRequest
      val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
        restore.retryInterpolationOnReentry(request, outgoing, { current }) { retries++ }
      }
      assertSame(request, restore.deferredFor(session))
      assertEquals(0, retries)
      current = duringCleanup()
      outgoing.complete()
      waiter.join()
      return retries
    }
    assertEquals(1, reenter { session })
    assertEquals(0, reenter { null })
    assertEquals(0, reenter { session.copy(generation = 42L, activeGeneration = 42L) })
    assertEquals(0, reenter { request.interpolationDeferred = false; session })
  }

  @Test fun sameItemLaunchPublishesBothNeighborsBeforeRestartRestoresTheOriginalPause() = runBlocking {
    for (paused in listOf(false, true)) for (duringLoad in listOf(false, true)) {
      val video = snapshot(paused)
      val item = PlaybackItem(video.mediaId, "file:///episode.mkv")
      val items = listOf(PlaybackItem("prev", "file:///prev"), item, PlaybackItem("next", "file:///next"))
      var queue = PlaybackQueueState(items = listOf(item), currentIndex = 0)
      val restart = MpvRestartReentry(video.mediaId, 5L, 3L)
      val host = Host()
      val reopen: () -> Unit = {
        assertTrue(restart.admit(item.stableId, 5L, 3L))
        queue = PlaybackQueueReducer.replace(queue, items, 1, true, false)
        assertEquals("prev", PlaybackQueueReducer.previous(queue)?.currentItem?.stableId)
        assertEquals("next", PlaybackQueueReducer.next(queue)?.currentItem?.stableId)
        host.current = restart.owns(6L, 3L) && restart.acceptsQueue(queue)
      }
      if (duringLoad) host.onLoad = reopen else host.onFreeze = reopen
      assertTrue(MpvInterpolationRestartTransaction.run(video, host))
      assertEquals(paused, host.restoredState?.paused)
      assertEquals(items, queue.items)
    }
  }

  @Test fun stopAndServiceNavigationRevokeTheRestartEvenAfterReturningToTheSameItem() = runBlocking {
    for (commands in 1L..2L) {
      val video = snapshot()
      val restart = MpvRestartReentry(video.mediaId, 5L, 3L)
      val host = Host().apply {
        onFreeze = {
          assertTrue(restart.admit(video.mediaId, 5L, 3L))
          current = restart.owns(6L, 3L + commands)
        }
      }
      assertFalse(MpvInterpolationRestartTransaction.run(video, host))
      assertEquals(listOf("freeze"), host.calls)
      assertFalse(restart.admit(video.mediaId, 6L, 3L + commands))
    }
  }

  @Test fun providerAndResolvedPathShareOnlyTheAdmittedSelection() {
    val uri = "content://media/video/42"
    val id = PlaybackIdentity.forUri(uri)
    val restart = MpvRestartReentry(id, 5L, 3L)
    assertFalse(restart.admit(id, 5L, 3L, uri, "content://media/video/43"))
    assertFalse(restart.owns(6L, 3L))
    assertTrue(restart.admit(id, 5L, 3L, uri, uri))
    val item = PlaybackItem(PlaybackIdentity.forLocalPath("/storage/video.mp4"), uri)
    assertTrue(restart.acceptsQueue(PlaybackQueueState(listOf(item), 0)))
    assertTrue(restart.acceptsQueue(PlaybackQueueState(listOf(item.copy(stableId = id)), 0)))
    val folder = PlaybackQueueState(listOf(item.copy(originalUri = "file:///storage/video.mp4")), 0)
    assertFalse(restart.acceptsQueue(folder))
    restart.resolvedPath("/storage/video.mp4")
    assertTrue(restart.acceptsQueue(folder))
    assertTrue(restart.admit(id, 6L, 3L, uri, uri))
    assertFalse(restart.acceptsQueue(folder))
  }

  @Test fun metadataCannotFillTheRetiredSlotOrReplaceADifferentRendererItem() {
    val item = PlaybackItem("a", "file:///a")
    val cover = item.copy(artworkUri = "content://cover")
    for (phase in listOf(PlaybackPhase.UNINITIALIZED, PlaybackPhase.INITIALIZING, PlaybackPhase.IDLE)) {
      val gap = PlaybackSessionState(phase = phase)
      assertSame(gap, gap.withQueueMetadata(cover))
    }
    val live = PlaybackSessionState(phase = PlaybackPhase.READY, currentItem = item)
    assertSame(live, live.withQueueMetadata(cover.copy(stableId = "other")))
    assertEquals(cover, live.withQueueMetadata(cover).currentItem)
  }

  @Test fun serviceNavigationWaitsWithoutPublishingASelectionAndRejectsReplacedTargets() {
    val queue = PlaybackQueueState(listOf("a", "b", "c").map { PlaybackItem(it, "file:///$it") }, 0)
    val navigation = MpvPendingNavigation()
    navigation.stage(queue, PlaybackQueueReducer::next)
    assertEquals(1, navigation.target(queue))
    navigation.stage(queue, PlaybackQueueReducer::next)
    assertEquals(2, navigation.target(queue))
    navigation.stage(queue, PlaybackQueueReducer::previous)
    assertEquals(1, navigation.target(queue))
    assertNull(navigation.target(queue.copy(items = queue.items.take(1))))
    navigation.stage(queue) { PlaybackQueueReducer.select(it, 2) }
    assertEquals(2, navigation.target(queue))
    assertEquals(0, queue.currentIndex)
    navigation.clear()
    assertNull(navigation.target(queue))
  }

  @Test fun failedReplacementCanRecoverOnlyTheStillOwnedReopen() {
    val restart = MpvRestartReentry("a", 5L, 3L)
    val failed = PlaybackSessionState(phase = PlaybackPhase.ERROR, generation = 8L)
    assertFalse(restart.needsRecovery(5L, 3L, failed, 8L))
    assertTrue(restart.admit("a", 5L, 3L))
    assertTrue(restart.needsRecovery(6L, 3L, failed, 8L))
    assertFalse(restart.needsRecovery(7L, 3L, failed, 8L))
    assertFalse(restart.needsRecovery(6L, 4L, failed, 8L))
    assertFalse(restart.needsRecovery(6L, 3L, failed, 9L))
    assertFalse(restart.needsRecovery(6L, 3L, failed.copy(phase = PlaybackPhase.READY), 8L))
  }

  @Test fun onlyConsecutiveSameItemRequestsCanKeepTheRenderer() {
    val restart = MpvRestartReentry("episode", 5L, 3L)
    assertFalse(restart.admit("other", 5L, 3L))
    assertFalse(restart.admit("episode", 6L, 3L))
    assertFalse(restart.owns(6L, 3L))
    assertTrue(restart.admit("episode", 5L, 3L))
    assertTrue(restart.admit("episode", 6L, 3L))
    assertTrue(restart.owns(7L, 3L))
    assertFalse(restart.owns(8L, 3L))
    assertFalse(restart.acceptsQueue(PlaybackQueueState(listOf(PlaybackItem("other", "file:///other")), 0)))
  }

  @Test fun reentryFollowsOnlyExplicitSuccessorsAndWaitsForReady() = runBlocking {
    val video = snapshot()
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    for (ready in listOf(false, true)) {
      val restore = MpvFramingRestore()
      val source = checkNotNull(restore.restartSource(session, 0.4f, "Fit" to -1f))
      val outgoing = Job()
      var current = session
      var retries = 0
      val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
        restore.retryInterpolationOnReentry(source.request, outgoing, { current }) { retries++ }
      }
      restore.carryForRestart(source, 42L, video.mediaId, 0.4f)
      val next = session.copy(generation = 42L, activeGeneration = 42L)
      current = if (ready) next else next.copy(activeGeneration = 0L, phase = PlaybackPhase.LOADING)
      outgoing.complete()
      waiter.join()
      assertEquals(if (ready) 1 else 0, retries)
      assertTrue(source.request.sharesInterpolation(restore.deferredFor(next)))
      val reopened = next.copy(generation = 43L, activeGeneration = 43L)
      val fresh = checkNotNull(restore.begin(reopened, 43L, video.mediaId, null))
      fresh.interpolationDeferred = true
      restore.retryInterpolationOnReentry(source.request, null, { reopened }) { fail("unrelated load") }
    }
  }

  @Test fun interpolationCanRestartWhileCropStillHasNoSavedFraming() = runBlocking {
    val video = snapshot().copy(doubleProperties = mapOf("video-zoom" to 0.0))
    val session = PlaybackSessionState(
      generation = video.sessionGeneration, activeGeneration = video.sessionGeneration,
      phase = PlaybackPhase.READY, currentItem = PlaybackItem(video.mediaId, "file:///episode.mkv"),
    )
    val next = session.copy(generation = 42L, activeGeneration = 42L)
    val restore = MpvFramingRestore()
    restore.begin(session, video.sessionGeneration, video.mediaId, "legacy")
    val source = checkNotNull(restore.restartSource(session, null, "Fit" to -1f))
    assertTrue(source.pending)
    val host = Host().apply {
      onLoad = { restore.carryForRestart(source, 42L, video.mediaId, null, "Fit" to -1f) }
      onRestore = { restore.replay(next, { fail("temporary Fit") }) { fail("temporary zoom") } }
    }
    assertTrue(MpvInterpolationRestartTransaction.run(video, host))
    assertEquals(host.requestedConfiguration, host.actualConfiguration)
    val retry = checkNotNull(restore.pendingFor(next))
    assertEquals("legacy", retry.legacyId)
    assertFalse(restore.canCapture(next))
    restore.finish(retry, next, true, { 0.7f }, { "Crop" to -1f })
    assertTrue(restore.canCapture(next))
    assertEquals(0.7f, restore.stateFor(next)?.zoomForRestart)
    assertEquals("Crop" to -1f, restore.stateFor(next)?.aspect)
  }

  @Test fun mediaChangedWhileFreezingCannotReconfigureWrongItem() = runBlocking {
    val host = Host().apply { onFreeze = { current = false } }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertEquals(listOf("freeze"), host.calls)
  }
  @Test fun sameItemNewerGenerationWhileFreezingCannotBeTornDown() = runBlocking {
    val host = Host().apply { onFreeze = { currentGeneration = 8L } }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertEquals(listOf("freeze"), host.calls)
  }
  @Test fun mediaChangedAfterLoadCannotApplyOldPositionOrTracksToNewItem() = runBlocking {
    val host = Host().apply { onLoad = { current = false } }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertNull(host.restoredState)
  }
  @Test fun staleRestoreNeverReportsSuccessfulApply() = runBlocking {
    val host = Host().apply { onRestore = { current = false } }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
  }
  @Test fun failedPauseAcknowledgementDoesNotTearDownPlayback() = runBlocking {
    val host = Host().apply { freezeAcknowledged = false }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertEquals(listOf("freeze"), host.calls)
  }
  @Test fun failedLoadCannotRunTrackRestoration() = runBlocking {
    val host = Host().apply { returnedGeneration = null }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
    assertNull(host.restoredState)
  }
  @Test fun failedRestoreAcknowledgementNeverClaimsSuccess() = runBlocking {
    val host = Host().apply { restoreAcknowledged = false }
    assertFalse(MpvInterpolationRestartTransaction.run(snapshot(), host))
  }
  @Test fun missingMediaOrNonFinitePositionCannotStartARestart() = runBlocking {
    for (invalid in listOf(snapshot().copy(mediaId = ""), snapshot().copy(positionSeconds = Double.NaN),
      snapshot().copy(positionSeconds = Double.POSITIVE_INFINITY), snapshot().copy(positionSeconds = -1.0),
      snapshot().copy(sessionGeneration = 0L))) {
      val host = Host()
      assertFalse(MpvInterpolationRestartTransaction.run(invalid, host))
      assertTrue(host.calls.isEmpty())
    }
  }
}
