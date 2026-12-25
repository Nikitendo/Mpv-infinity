package app.infinity.mpvz.ui.player

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NativeDynamicCropTest {
  private val detector = LetterboxDetector()
  private fun frame(isLit: (Int, Int) -> Boolean) = IntArray(80 * 256) { i ->
    if (isLit(i % 80, i / 80)) 0xff807050.toInt() else 0xff000000.toInt()
  }

  private val tracker = LetterboxTracker()
  private fun observe(frame: IntArray): Float {
    tracker.observe(detector.measure(frame))
    return tracker.scale(2400, 1440)
  }
  private val wide = frame { _, y -> y in 55..200 }
  private val mid = frame { _, y -> y in 32..223 }
  private val full = frame { _, _ -> true }
  private val wideScale = 2400f / 1440

  @Test fun mpvFitUsesDisplayAspectAndOnlySamplesThePicture() {
    assertEquals(576, fittedVideoWidth(960, 432, 4.0 / 3))
    // PAL 720x576 stored at 5:4, displayed with SAR 16:15.
    assertEquals(576, fittedVideoWidth(960, 432, (720.0 / 576) * (16.0 / 15)))
    assertEquals(768, fittedVideoWidth(960, 432, 16.0 / 9))
    assertEquals(960, fittedVideoWidth(960, 432, 2.4))
    assertEquals(432, fittedVideoWidth(432, 960, 4.0 / 3))
    assertEquals(0, fittedVideoWidth(960, 432, Double.NaN))
    assertEquals(0, fittedVideoWidth(0, 0, 1.0))
    val width = fittedVideoWidth(960, 432, 4.0 / 3)
    repeat(4) { observe(mid) }
    assertEquals(768f, width * tracker.scale(960, width), 0.01f)
    repeat(4) { observe(wide) }
    assertEquals(960f, width * tracker.scale(960, width), 0.01f)
    assertEquals(1f, tracker.scale(432, 432), 0f)
  }

  @Test fun lowerCaptionCanBePresentFromTheVeryFirstFrame() {
    val caption = frame { x, y -> y in 55..200 || (y in 218..226 && x in 24..55) }
    assertEquals(detector.measure(wide), detector.measure(caption))
    repeat(3) { observe(caption) }
    assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    assertNull(detector.measure(frame { _, y -> y in 55..231 }))
    assertNull(detector.measure(frame { _, y -> y in 55..200 || y in 218..226 }))
    assertNull(detector.measure(frame { x, y -> y in 218..226 && x in 24..55 }))
  }

  private val src by lazy {
    val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
      .first { File(it, "app/src/main/java/app/infinity/mpvz").isDirectory }
    File(root, "app/src/main/java/app/infinity/mpvz/ui/player")
  }

  @Test fun nativeCanOpenAspectControlsEvenWhenMpvOwnsGeometry() {
    val button = File(src, "controls/PlayerControlsShared.kt").readText()
      .substringAfter("PlayerButton.ASPECT_RATIO ->").substringBefore("ControlsButton(")
    assertTrue(button.contains("!viewModel.isNativeEngineActive()"))
    val sheets = File(src, "controls/PlayerSheets.kt").readText()
    val guard = sheets.substringBefore("MpvConfigOwnedSheet(onDismissRequest)")
    assertTrue(guard.contains("Sheets.AspectRatios -> if (nativeActive) null"))
    assertTrue(sheets.contains(
      "dynamicAllowed = nativeActive || !isAnyMpvOptionOwnedByConfig(MpvConfigControlledFeatures.DYNAMIC_CROP)",
    ))
  }

  @Test fun staleCopySchedulesAnotherReadBeforeProcessingAnyEvidence() {
    val finish = File(src, "SurfaceCropController.kt").readText()
      .substringAfter("fun finish(").substringBefore("tracker.observe(")
    val stale = finish.substringAfter("pending = false", "").substringAfter("epoch != sampleEpoch", "")
      .substringBefore("} else")
    assertTrue(stale.substringAfter("reads.reset()", "").contains("sample()"))
  }

  @Test fun coalescedClockUpdatesAtHighSpeedDoNotInterruptConfirmation() {
    assertFalse(cropClockJump(0.8, 200, 4.0, paused = false))
    assertFalse(cropClockJump(1.0, 1000, null, paused = false))
    assertTrue(cropClockJump(4.0, 200, 4.0, paused = false))
    assertTrue(cropClockJump(1.0, 5000, 4.0, paused = true))
    assertTrue(cropClockJump(-2.0, 20, 1.0, paused = false))
  }

  @Test fun aLongPauseCannotMaskASeekOnTheFirstResumedFrame() {
    val clock = CropPlaybackClock()
    assertFalse(clock.advanced(10.0, 100, 1.0))
    clock.onPauseChanged(true, 200)
    clock.onPauseChanged(false, 60_000)
    assertTrue(clock.advanced(15.0, 60_020, 1.0))
    clock.onPauseChanged(true, 60_030)
    assertTrue(clock.advanced(20.0, 90_000, 1.0))
    clock.onPauseChanged(false, 120_000)
    assertFalse(clock.advanced(20.8, 120_200, 4.0))
  }

  @Test fun sameItemRestartPreservesVisiblePinchPanAndNewerGestures() {
    val parked = MpvRestartFraming(1, 0f, 0.6f, 0f, 0f)
    assertEquals(parked, parked.resolve(parked, cropActive = true))
    assertEquals(0.6f, parked.resolve(parked, cropActive = false).visibleZoom, 0f)
    val pinch = MpvRestartFraming(2, 1.2f, 1.2f, 120f, -80f)
    assertEquals(pinch, pinch.resolve(pinch, cropActive = true))
    assertEquals(pinch, parked.resolve(pinch, cropActive = true))
    val reset = MpvRestartFraming(3, 0f, null, 0f, 0f)
    assertEquals(reset, pinch.resolve(reset, cropActive = false))
  }

  @Test fun panOnlyResetKeepsCapturedRendererZoomEvenWhenTheScreenStartedAtFit() {
    val saved = MpvRestartFraming(1, 0.75f, null, 12f, 20f, panRevision = 4)
    val centered = MpvRestartFraming(1, 0f, null, 0f, 0f, panRevision = 5)
    assertEquals(centered.copy(visibleZoom = 0.75f), saved.resolve(centered, cropActive = false))
    val edited = centered.copy(revision = 2, visibleZoom = 0.4f)
    assertEquals(edited, saved.resolve(edited, cropActive = false))
  }

  @Test fun pausedZoomResetToleratesBusyCopiesAndTwoInconclusiveReads() = kotlinx.coroutines.runBlocking {
    for (first in 0..7) for (second in first + 1..8) {
      tracker.reset()
      var attempts = 0
      var accepted = 0
      var streak = 0
      var pending = false
      refreshCropAfterZoom(
        paused = { true },
        sample = {
          pending = attempts++ % 2 != 0
          pending
        },
        validStreak = { streak },
        recover = { error("Two misses should not need recovery") },
        waitForRead = {
          if (pending) {
            val miss = accepted == first || accepted == second
            tracker.observe(if (miss) null else detector.measure(wide))
            streak = if (miss) 0 else streak + 1
            accepted++
          }
        },
      )
      assertTrue(accepted in 3..9)
      assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    }
  }

  @Test fun pausedZoomRefreshBoundsStallsErrorsAndCancellation() = kotlinx.coroutines.runBlocking {
    for (available in listOf(false, true)) {
      var attempts = 0
      var retries = 0
      refreshCropAfterZoom({ true }, { attempts++; available }, { 0 }, { attempts++ }) { if (it == 1000L) retries++ }
      assertEquals(if (available) 10 else 19, attempts)
      assertEquals(1, retries)
    }
    for (cancelAt in listOf(128L, 1000L)) {
      var paused = true
      var started = 0
      refreshCropAfterZoom({ paused }, { started++; true }, { 0 }, { started++ }) { if (it == cancelAt) paused = false }
      assertEquals(if (cancelAt == 128L) 1 else 9, started)
    }
  }

  @Test fun delayedPausedRetryCanConfirmANewFormat() = kotlinx.coroutines.runBlocking {
    for (latency in listOf(10L, 210L, 600L, 5000L)) {
      tracker.reset()
      var attempts = 0
      var now = 0L
      var next: (() -> Unit)? = null
      refreshCropAfterZoom(
        paused = { true },
        sample = { attempts++; true },
        validStreak = { 0 },
        recover = {
          recoverPausedCrop(
            eligible = { true },
            request = { valid ->
              attempts++
              check(next == null)
              next = {
                now += latency
                tracker.observe(detector.measure(wide))
                valid()
              }
            },
            postNext = { read -> next = { now += 128L; read() } },
          )
        },
        waitForRead = { now += it },
      )
      assertEquals(10, attempts)
      repeat(5) {
        val run = checkNotNull(next)
        next = null
        run()
      }
      assertNull(next)
      assertEquals(12, attempts)
      assertEquals(9 * 128L + 1000L + 3 * latency + 2 * 128L, now)
      assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    }
  }

  @Test fun slowPartialBurstStillGetsBoundedConfirmation() = kotlinx.coroutines.runBlocking {
    var now = 0L
    var pendingUntil = 0L
    var valid = 0
    var copies = 0
    refreshCropAfterZoom(
      paused = { true },
      sample = {
        if (now < pendingUntil) false else {
          copies++
          pendingUntil = now + 1500L
          true
        }
      },
      validStreak = { valid },
      recover = {
        recoverPausedCrop(
          eligible = { valid < 3 },
          request = { success -> copies++; valid++; success() },
          postNext = { it() },
        )
      },
      waitForRead = { elapsed ->
        now += elapsed
        if (now >= pendingUntil && pendingUntil > 0L) {
          valid++
          pendingUntil = 0L
        }
      },
    )
    assertEquals(3, valid)
    assertEquals(3, copies)
  }

  @Test fun recoveryStopsOnFailureOrLossOfEligibility() {
    var active = true
    var started = 0
    var queued: (() -> Unit)? = null
    recoverPausedCrop({ active }, { started++ }, { queued = it })
    assertNull(queued)
    recoverPausedCrop({ active }, { valid -> started++; valid() }, { queued = it })
    active = false
    checkNotNull(queued).invoke()
    assertEquals(2, started)
  }

  @Test fun controllerRecoveryDistinguishesFailedCopiesFromAmbiguousPixels() = kotlinx.coroutines.runBlocking {
    for (failure in listOf(false, true)) for (resume in listOf(false, true)) {
      var paused = true
      var pending = false
      var copies = 0
      val queue = ArrayDeque<() -> Unit>()
      val refresh = SurfaceCropController.PausedRefresh(
        requestSample = {
          check(!pending)
          pending = true
          copies++
          true
        },
        pending = { pending },
        eligible = { true },
        postNext = { queue.addLast(it) },
      )
      refresh.start({ paused }) {
        if (pending) {
          pending = false
          refresh.finish(null, failed = true)
        }
      }
      assertEquals(10, copies)
      assertTrue(pending)
      pending = false
      refresh.finish(null, failed = failure)
      assertEquals(if (failure) 0 else 1, queue.size)
      if (resume) paused = false
      repeat(3) {
        queue.removeFirstOrNull()?.invoke()
        if (pending) {
          pending = false
          refresh.finish(null, failed = false)
        }
      }
      assertEquals(if (failure || resume) 10 else 12, copies)
      assertTrue(queue.isEmpty())
    }
  }

  private fun videoSession(phase: PlaybackPhase = PlaybackPhase.READY) = PlaybackSessionState(
    generation = 12L, activeGeneration = 12L, phase = phase,
    currentItem = PlaybackItem("episode", "file:///episode.mkv"),
  )

  @Test fun pendingSeekAllowsHandoffWithoutEnablingTheCropSwitch() {
    val loading = videoSession(PlaybackPhase.LOADING)
    assertFalse(loading.readyForCrop)
    assertTrue(loading.hasActiveItem(12L, "episode"))
    assertFalse(loading.hasActiveItem(12L, "other"))
    assertFalse(loading.copy(activeGeneration = 0L).hasActiveItem(12L, "episode"))
    assertFalse(loading.copy(phase = PlaybackPhase.STOPPING).hasActiveItem(12L, "episode"))
    assertTrue(videoSession().readyForCrop)
  }

  @Test fun aReplacementScreenCanCompleteTheSameRestoreExactlyOnce() {
    for (phase in listOf(PlaybackPhase.LOADING, PlaybackPhase.READY, PlaybackPhase.BACKGROUND)) {
      for (saved in listOf(0f, 0.75f, null)) {
        val restore = MpvFramingRestore()
        val session = videoSession(phase)
        val old = checkNotNull(restore.begin(session, 12L, "episode", "legacy"))
        val applied = mutableListOf<Float>()
        val savedAspect = "Fit" to 1.85f
        restore.finish(old, session, false, { error("old owner wrote zoom") }, { error("old owner wrote aspect") })
        val successor = checkNotNull(restore.pendingFor(videoSession()))
        assertSame(old, successor)
        assertEquals("legacy", successor.legacyId)
        restore.finish(successor, videoSession(), true, { (saved ?: 0.2f).also { applied += it } }, { savedAspect })
        restore.finish(old, videoSession(), true, { error("duplicate zoom") }, { error("duplicate aspect") })
        assertNull(restore.pendingFor(session))
        assertNull(restore.begin(session, 12L, "episode", null))
        assertEquals(savedAspect, restore.stateFor(session)?.aspect)
        assertEquals(listOf(saved ?: 0.2f), applied)
      }
    }
  }

  @Test fun zoomAndAspectEditsSurviveIndependentlyBeforeDuringAndAfterHandoff() {
    val outgoing = videoSession(PlaybackPhase.LOADING)
    val successor = videoSession()
    val manual = "Crop" to -1f
    val saved = "Fit" to 1.85f
    // 0 before FILE_LOADED, 1 during the read, 2 on the successor, 3 no edit.
    for (zoomAt in 0..3) for (aspectAt in 0..3) {
      val restore = MpvFramingRestore()
      fun edits(at: Int, session: PlaybackSessionState) {
        if (at == zoomAt) restore.zoomEdited(session)
        if (at == aspectAt) restore.aspectEdited(session, manual)
      }
      edits(0, outgoing)
      restore.begin(outgoing, 12L, "episode", "legacy")
      edits(1, outgoing)
      val state = checkNotNull(restore.stateFor(successor))
      assertEquals(zoomAt <= 1, state.zoomKnown)
      assertEquals(if (aspectAt <= 1) manual else null, state.aspect)
      val ticket = restore.pendingFor(successor)
      edits(2, successor)
      var zoomWrites = 0
      var aspectWrites = 0
      if (ticket != null) {
        restore.finish(ticket, successor, true, { zoomWrites++; 0.2f }, { aspectWrites++; saved })
      }
      assertEquals(if (zoomAt == 3) 1 else 0, zoomWrites)
      assertEquals(if (aspectAt == 3) 1 else 0, aspectWrites)
      val finished = checkNotNull(restore.stateFor(successor))
      assertTrue(finished.zoomKnown)
      assertEquals(if (aspectAt == 3) saved else manual, finished.aspect)
      assertNull(restore.pendingFor(successor))
    }
  }

  @Test fun cropCannotCaptureTemporaryZoomOrAspectWhileTheOtherFieldIsLoading() {
    val session = videoSession()
    for (zoom in listOf(false, true)) for (aspect in listOf(false, true)) {
      val restore = MpvFramingRestore()
      val ticket = checkNotNull(restore.begin(session, 12L, "episode", null))
      if (zoom) restore.zoomEdited(session)
      if (aspect) restore.aspectEdited(session, "Crop" to -1f)
      assertEquals(zoom && aspect, restore.canCapture(session))
      var zoomRestored = false
      restore.finish(ticket, session, true, { zoomRestored = true; 0.2f }, { "Fit" to -1f })
      assertEquals(!zoom, zoomRestored)
      assertTrue(restore.canCapture(session))
      assertFalse(restore.canCapture(videoSession(PlaybackPhase.LOADING)))
    }
  }

  @Test fun interpolationReplaySettlesBothFieldsBeforeTheNextEdit() {
    val session = videoSession()
    val aspect = "Fit" to 1.85f
    for (editZoom in listOf(true, false)) {
      val restore = MpvFramingRestore()
      restore.restoredAfterRestart(session, 12L, "episode", aspect)
      if (editZoom) restore.zoomEdited(session) else restore.aspectEdited(session, "Crop" to -1f)
      val edited = checkNotNull(restore.stateFor(session))
      assertTrue(edited.zoomKnown)
      assertEquals(if (editZoom) aspect else ("Crop" to -1f), edited.aspect)
      assertNull(restore.begin(session, 12L, "episode", null))
      restore.restoredAfterRestart(session, 11L, "episode", aspect)
      restore.restoredAfterRestart(session, 12L, "other", aspect)
      assertSame(edited, restore.stateFor(session))
    }
  }

  @Test fun readyServiceAttachmentWithoutAReadDoesNotBlockTheCropSwitch() {
    val session = videoSession()
    for (zoom in listOf(false, true)) {
      val restore = MpvFramingRestore()
      if (zoom) restore.zoomEdited(session) else restore.aspectEdited(session, "Crop" to -1f)
      assertTrue(restore.canCapture(session))
      assertFalse(restore.canCapture(videoSession(PlaybackPhase.LOADING)))
      // If FILE_LOADED is subsequently delivered, only the missing field blocks capture.
      val request = checkNotNull(restore.begin(session, 12L, "episode", null))
      assertFalse(restore.canCapture(session))
      restore.finish(request, session, true, { 0f }, { "Fit" to -1f })
      assertTrue(restore.canCapture(session))
    }
  }

  @Test fun failedLookupsDoNotPublishDefaultsOrLoseTheRetry() {
    val activity = File(src, "PlayerActivity.kt").readText()
    val resume = activity.substringAfter("private fun resumeFramingRestore(")
      .substringBefore("private fun attachToPlaybackSession(")
    val failure = resume.substringAfter("catch (error: Exception)").substringBefore("finishFramingRestore(")
    val armed = failure.indexOf("failedFramingRead = pending")
    val exit = failure.indexOf("return@launch")
    assertTrue("A failed read must arm retry before returning", armed >= 0 && armed < exit)
    assertFalse(activity.contains("finishFramingRestore(framingRequest, null)"))

    val session = videoSession()
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, 12L, "episode", null))
    restore.aspectEdited(session, "Crop" to -1f)
    val retry = checkNotNull(restore.pendingFor(session))
    assertSame(request, retry)
    assertFalse(checkNotNull(restore.stateFor(session)).zoomKnown)
    var restored = false
    restore.finish(retry, session, true, { restored = true; 0.2f }, { error("lost aspect edit") })
    assertTrue(restored)
    assertTrue(restore.canCapture(session))
  }

  @Test fun framingReadersAndModeChangesDoNotCreateUnrelatedWrites() {
    val activity = File(src, "PlayerActivity.kt").readText()
    val resume = activity.substringAfter("private fun resumeFramingRestore(")
      .substringBefore("private fun attachToPlaybackSession(")
    assertTrue(resume.contains("readPlaybackState(pending.mediaId, pending.legacyId)"))
    val read = activity.substringAfter("private suspend fun readPlaybackState(")
      .substringBefore("private suspend fun loadVideoPlaybackState(")
    assertTrue(read.contains("getVideoDataByTitle(legacyKey)"))
    assertTrue(read.contains("providerBackingKey"))
    assertFalse(read.contains("upsert("))
    val vm = File(src, "PlayerViewModel.kt").readText()
    val manual = vm.substringAfter("private fun stopDynamicCropForManualAspect()").substringBefore("fun setDynamicCrop(")
    assertFalse(manual.contains("noteZoomEdit("))
    val replay = activity.substringAfter("viewModel.restoreMpvFraming(savedTransform)").substringBefore("viewModel.restoreABLoopState")
    assertTrue(replay.contains("framingRestore.restoredAfterRestart("))
  }

  @Test fun stoppingDynamicCropRestoresParkedValuesOnlyWhenDisabling() {
    val vm = File(src, "PlayerViewModel.kt").readText()
    val toggle = vm.substringAfter("fun setDynamicCrop(").substringBefore("fun setAutoCropBlackBars(")
    val capture = toggle.substringBefore("val manualZoom =")
    assertTrue(capture.contains("framingRestore.canCapture("))
    assertTrue(capture.contains("if (enabled && !canCapture)"))
    assertTrue(toggle.contains("if (canCapture) noteZoomEdit(manualCropZoom) else zoomRevision++"))
    val disable = toggle.substringAfter("if (!enabled) {", "")
    assertFalse(toggle.substringBefore("if (!enabled) {").contains("restoreManualCropZoom"))
    assertTrue(disable.contains("restoreZoom = ::restoreManualCropZoom"))
    assertTrue(toggle.contains("if (canCapture) hostOrNull?.onVideoAspectChanged() else hostOrNull?.retryFailedFramingRead()"))
    val fixed = vm.substringAfter("fun setAutoCropBlackBars(").substringBefore("playerPreferences.autoCropBlackBars.set(enabled)")
    assertTrue(fixed.contains("setDynamicCrop(false)"))
  }

  @Test fun disablingCropNotifiesTheHostAfterRestoringTheManualAspectAndPreservesMissingZoom() {
    val session = videoSession()
    val manual = "Fit" to 2.39f
    for (zoomKnown in listOf(false, true)) {
      val restore = MpvFramingRestore()
      val pending = checkNotNull(restore.begin(session, 12L, "episode", null))
      if (zoomKnown) restore.zoomEdited(session)
      val events = mutableListOf<String>()
      restore.restoreAfterCropDisabled(
        pendingSession = session,
        manualAspect = manual,
        restoreZoom = { events += "zoom" },
        restoreAspect = { assertEquals(manual, it); events += "aspect" },
        onFramingChanged = {
          assertEquals(manual, restore.stateFor(session)?.aspect)
          events += "notified"
        },
      )
      assertEquals(listOf("zoom", "aspect", "notified"), events)
      assertEquals(zoomKnown, restore.canCapture(session))
      var zoomReads = 0
      restore.finish(pending, session, true, { zoomReads++; 0.2f }, { "Stretch" to -1f })
      assertEquals(if (zoomKnown) 0 else 1, zoomReads)
      assertEquals(manual, restore.stateFor(session)?.aspect)
      assertNull(restore.pendingFor(session))
    }
  }

  @Test fun disablingCropWithoutAParkedAspectOrWithNativeDoesNotSettleAnMpvRead() {
    val session = videoSession()
    for (native in listOf(false, true)) {
      val restore = MpvFramingRestore()
      val pending = checkNotNull(restore.begin(session, 12L, "episode", null))
      val manual = if (native) "Fit" to 1.85f else null
      var zoomRestored = false
      restore.restoreAfterCropDisabled(
        pendingSession = session.takeUnless { native },
        manualAspect = manual,
        restoreZoom = { zoomRestored = true },
        restoreAspect = { assertEquals(manual, it) },
        onFramingChanged = { fail("Published unrelated aspect") },
      )
      assertTrue(zoomRestored)
      assertNull(restore.stateFor(session)?.aspect)
      assertSame(pending, restore.pendingFor(session))
    }
  }

  @Test fun disablingCropReleasesAQueuedShortcutEvenIfNeitherSettingHasLoaded() {
    val session = videoSession()
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, 12L, "episode", null))
    request.interpolationDeferred = true
    var notifications = 0
    restore.restoreAfterCropDisabled(session, null, {}, { assertNull(it) }) {
      notifications++
    }
    assertEquals(1, notifications)
    assertSame(request, restore.pendingFor(session))
    assertFalse(restore.canCapture(session))
  }

  @Test fun deferredShortcutFollowsTheExactLoadAcrossOwnersButNotAReopen() {
    val session = videoSession()
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, 12L, "episode", null))
    request.interpolationDeferred = true
    val successor = session.copy(phase = PlaybackPhase.BACKGROUND)
    restore.finish(request, session, false, { error("lost ownership") }, { error("lost ownership") })
    restore.finish(request, successor, true, { 0f }, { "Crop" to -1f })
    assertSame(request, restore.deferredFor(successor))
    val reopened = session.copy(generation = 13L, activeGeneration = 13L)
    assertNull(restore.deferredFor(reopened))
    assertNull(restore.deferredFor(session.copy(currentItem = PlaybackItem("other", "file:///other"))))
    request.interpolationDeferred = false
    assertNull(restore.deferredFor(successor))
    restore.begin(reopened, 13L, "episode", null)
    assertNull(restore.deferredFor(reopened))
  }

  @Test fun untrackedCropRestartDistinguishesUnreadAspectFromManualFit() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    for (manual in listOf(null, "Fit" to -1f)) {
      val restore = MpvFramingRestore()
      val source = checkNotNull(restore.restartSource(session, 0.4f, manual))
      assertFalse(source.started)
      assertEquals(manual, source.aspect)
      restore.carryForRestart(source, 14L, "episode", 0.4f, manual)
      val applied = mutableListOf<Pair<String, Float>>()
      restore.replay(next, { applied += it }) { assertEquals(0.4f, it) }
      assertEquals(listOfNotNull(manual), applied)
      assertEquals(manual != null, restore.canCapture(next))
      if (manual == null) {
        val pending = checkNotNull(restore.pendingFor(next))
        restore.finish(pending, next, true, { error("zoom already replayed") }, { "Crop" to -1f })
        assertEquals("Crop" to -1f, restore.stateFor(next)?.aspect)
      }
    }
  }

  @Test fun pinchBeforeStartFileSurvivesReattachmentWithoutPublishingTheRetiredRenderer() {
    val session = videoSession()
    val reserved = session.copy(generation = 14L, phase = PlaybackPhase.LOADING)
    val next = reserved.copy(activeGeneration = 14L)
    val restore = MpvFramingRestore()
    val source = checkNotNull(restore.restartSource(session, 0.4f, "Fit" to -1f))
    assertNull(restore.reservedFor(reserved))
    restore.carryForRestart(source, 14L, "episode", 0.4f)
    restore.zoomEdited(reserved, 0.8f)
    restore.zoomEdited(reserved.copy(currentItem = PlaybackItem("other", "file:///other")), 0.1f)
    restore.zoomEdited(reserved.copy(generation = 15L), 0.2f)
    assertNull(restore.stateFor(reserved))
    assertFalse(checkNotNull(restore.stateFor(next)).zoomKnown)
    val applied = mutableListOf<Float>()
    repeat(2) { restore.replay(next, {}) { applied += it } }
    assertEquals(listOf(0.8f), applied)
    assertTrue(checkNotNull(restore.stateFor(next)).complete)
  }

  @Test fun readyReplacementCannotCaptureDefaultsBeforeReplayEvenAfterOneGesture() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    val manual = "Fit" to 2.39f
    for (serviceOnly in listOf(false, true)) for (edit in listOf("none", "zoom", "aspect", "both")) {
      val restore = MpvFramingRestore()
      if (!serviceOnly) restore.restoredAfterRestart(session, 12L, "episode", manual)
      val source = checkNotNull(restore.restartSource(session, 0.8f, manual))
      assertTrue(source.complete)
      restore.carryForRestart(source, 14L, "episode", 0.8f, manual)
      assertFalse(restore.canCapture(next))
      val zoomEdited = edit == "zoom" || edit == "both"
      val aspectEdited = edit == "aspect" || edit == "both"
      if (zoomEdited) restore.zoomEdited(next, 0.3f)
      if (aspectEdited) restore.aspectEdited(next, "Crop" to -1f)
      assertEquals(edit == "both", restore.canCapture(next))
      var zoom: Float? = null
      var aspect: Pair<String, Float>? = null
      restore.replay(next, { aspect = it }) { zoom = it }
      assertEquals(if (zoomEdited) null else 0.8f, zoom)
      assertEquals(if (aspectEdited) null else manual, aspect)
      assertTrue(restore.canCapture(next))
      assertNull(restore.pendingFor(next))
    }
  }

  @Test fun unfinishedReadAllowsLiveRestartAndKeepsUnknownFieldsProtected() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    for (zoomKnown in listOf(true, false)) {
      val restore = MpvFramingRestore()
      val failed = checkNotNull(restore.begin(session, 12L, "episode", "legacy"))
      if (zoomKnown) restore.zoomEdited(session) else restore.aspectEdited(session, "Crop" to -1f)
      val source = checkNotNull(restore.stateFor(session))
      restore.carryForRestart(source, 14L, "other", 0.6f)
      assertSame(failed, restore.pendingFor(session))
      restore.carryForRestart(source, 14L, "episode", 0.6f)
      val retry = checkNotNull(restore.pendingFor(next))
      assertNotSame(failed, retry)
      assertEquals("legacy", retry.legacyId)
      assertFalse(restore.canCapture(next))
      assertNull(restore.deferredFor(next))
      restore.carryForRestart(source, 15L, "episode", 0.6f)
      assertSame(retry, restore.pendingFor(next))
      assertFalse(checkNotNull(restore.stateFor(next)).zoomKnown)
      val replayed = mutableListOf<Float>()
      restore.replay(next, {}) { replayed += it }
      restore.replay(next, {}) { fail("duplicate replay") }
      assertEquals(if (zoomKnown) listOf(0.6f) else emptyList<Float>(), replayed)
      var zoomReads = 0
      restore.finish(retry, next, true, { zoomReads++; 0.2f }, { "Fit" to 2.39f })
      assertEquals(if (zoomKnown) 0 else 1, zoomReads)
      assertEquals(if (zoomKnown) "Fit" to 2.39f else "Crop" to -1f, restore.stateFor(next)?.aspect)
      assertTrue(restore.canCapture(next))
    }
  }

  @Test fun editsOnEitherSideOfTheRestartKeepTheOtherFieldPending() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L, phase = PlaybackPhase.LOADING)
    val aspect = "Fit" to 2.39f
    for (before in listOf(false, true)) for (editZoom in listOf(false, true)) {
      val restore = MpvFramingRestore()
      restore.begin(session, 12L, "episode", "legacy")
      val source = checkNotNull(restore.stateFor(session))
      fun edit() {
        if (editZoom) restore.zoomEdited(next, 0.7f) else restore.aspectEdited(next, aspect)
      }
      if (before) edit()
      restore.carryForRestart(source, 14L, "episode", 0f)
      if (!before) edit()
      restore.zoomEdited(session, 1f)
      restore.aspectEdited(session, "Stretch" to -1f)
      val pending = checkNotNull(restore.pendingFor(next))
      assertEquals("legacy", pending.legacyId)
      val current = checkNotNull(restore.stateFor(next))
      assertEquals(editZoom, current.zoomKnown)
      assertEquals(if (editZoom) null else aspect, current.aspect)
      restore.replay(next, {}) { fail("Live zoom was never read") }
      restore.finish(pending, next, true, { assertFalse(editZoom); 0.2f }, { assertTrue(editZoom); aspect })
      assertTrue(checkNotNull(restore.stateFor(next)).complete)
    }
  }

  @Test fun zoomEditedDuringFreezeSurvivesTransferButCannotOverrideANewerGesture() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    for (newer in listOf(false, true)) {
      val restore = MpvFramingRestore()
      restore.begin(session, 12L, "episode", null)
      val source = checkNotNull(restore.stateFor(session))
      restore.zoomEdited(session, 0.8f)
      restore.carryForRestart(source, 14L, "episode", 0f)
      if (newer) restore.zoomEdited(next, 0.2f)
      val applied = mutableListOf<Float>()
      restore.replay(next, {}) { applied += it }
      assertEquals(if (newer) emptyList<Float>() else listOf(0.8f), applied)
      assertTrue(checkNotNull(restore.stateFor(next)).zoomKnown)
      assertNotNull(restore.pendingFor(next))
    }
  }

  @Test fun completedReadDuringFreezeReplaysBothFieldsWithoutAnotherLookup() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    val restore = MpvFramingRestore()
    val request = checkNotNull(restore.begin(session, 12L, "episode", null))
    val source = checkNotNull(restore.stateFor(session))
    val aspect = "Fit" to 2.39f
    restore.finish(request, session, true, { 0.65f }, { aspect })
    restore.carryForRestart(source, 14L, "episode", 0f)
    val applied = mutableListOf<Float>()
    restore.replay(next, {}) { applied += it }
    assertEquals(listOf(0.65f), applied)
    assertEquals(aspect, restore.stateFor(next)?.aspect)
    assertNull(restore.pendingFor(next))
    assertTrue(restore.canCapture(next))
  }

  @Test fun enablingCropDuringFreezeKeepsTheParkedZoomInsteadOfFitOrTheSavedRow() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    for (parked in listOf(0.8f, null)) {
      val restore = MpvFramingRestore()
      restore.begin(session, 12L, "episode", null)
      val source = checkNotNull(restore.stateFor(session))
      restore.zoomEdited(session, 0.8f)
      restore.aspectEdited(session, "Crop" to -1f)
      assertTrue(restore.canCapture(session))
      restore.zoomEdited(session, parked)
      restore.carryForRestart(source, 14L, "episode", 0f)
      val retry = checkNotNull(restore.pendingFor(next))
      val applied = mutableListOf<Float>()
      restore.replay(next, {}) { applied += it }
      restore.finish(retry, next, true, { error("stale saved zoom") }, { error("stale aspect") })
      assertEquals(listOf(0.8f), applied)
      assertTrue(restore.canCapture(next))
    }
  }

  @Test fun liveZoomWinsOverAnEarlierEditButNotAnEditAfterCapture() {
    val session = videoSession()
    val next = session.copy(generation = 14L, activeGeneration = 14L)
    val last = next.copy(generation = 16L, activeGeneration = 16L)
    for ((live, late, expected) in listOf(
      Triple(0.6f, null, 0.6f),
      Triple(null, null, 0.8f),
      Triple(0.6f, 0.8f, 0.8f),
      Triple(0.6f, 0f, 0f),
    )) {
      val restore = MpvFramingRestore()
      restore.begin(session, 12L, "episode", null)
      restore.zoomEdited(session, 0.8f)
      val source = checkNotNull(restore.stateFor(session))
      if (late != null) restore.zoomEdited(session, late)
      restore.carryForRestart(source, 14L, "episode", live)
      val applied = mutableListOf<Float>()
      restore.replay(next, {}) { applied += it }
      assertEquals(listOf(expected), applied)
      // Replaying the previous zoom must not hide a later change made by mpv.
      restore.carryForRestart(checkNotNull(restore.stateFor(next)), 16L, "episode", 0.35f)
      restore.replay(last, {}) { applied += it }
      assertEquals(listOf(expected, 0.35f), applied)
    }
  }

  @Test fun disablingCropDuringMpvRestartRestoresTheManualAspectUnlessEditedAgain() {
    val activity = File(src, "PlayerActivity.kt").readText()
    val restore = activity.substringAfter("else if (capturedWithCrop && useCapturedAspect)")
      .substringBefore("viewModel.restoreMpvFraming(savedTransform)")
    assertTrue(restore.contains("playerPreferences.rememberVideoAspectPerVideo.get()"))
    assertTrue(restore.contains("viewModel.restoreVideoAspect(savedFraming.first, savedFraming.second, showUpdate = false)"))
    assertTrue(restore.contains("viewModel.restoreSavedVideoAspect(showUpdate = false)"))
  }

  @Test fun differentItemsAndRetiredGenerationsCannotConsumeAPendingRestore() {
    val session = videoSession()
    val restore = MpvFramingRestore()
    val old = checkNotNull(restore.begin(session, 12L, "episode", null))
    val next = session.copy(generation = 13L, activeGeneration = 13L)
    for (other in listOf(next, session.copy(activeGeneration = 0L),
      session.copy(currentItem = PlaybackItem("other", "file:///other.mkv")))) {
      assertNull(restore.pendingFor(other))
      restore.finish(old, other, true, { error("wrong zoom") }, { error("wrong aspect") })
    }
    val fresh = checkNotNull(restore.begin(next, 13L, "episode", null))
    restore.finish(old, session, true, { error("stale zoom") }, { error("stale aspect") })
    assertSame(fresh, restore.pendingFor(next))
  }

  @Test fun openingTheZoomSheetDoesNotEditTheParkedZoom() {
    val sheet = File(src, "controls/components/sheets/VideoZoomSheet.kt").readText()
    val init = sheet.substringAfter("val panAndZoomEnabled by").substringBefore("PlayerSheet(onDismissRequest")
    assertFalse(init.contains("onSetVideoZoom"))
    assertTrue(sheet.substringAfter("onZoomChange = {").substringBefore("onSetAsDefault =").contains("onSetVideoZoom(newZoom)"))
    assertTrue(sheet.substringAfter("onReset = {").substringBefore("onPanAndZoomToggle =").contains("onSetVideoZoom(0f)"))
  }

  @Test fun failedReadRetriesOnceUnlessZoomOrAnotherReadIntervenes() {
    var now = 100L
    var zoom = 0f
    var retries = 0
    var queued: Pair<Long, () -> Unit>? = null
    lateinit var reads: CropReadSchedule
    reads = CropReadSchedule(
      eligible = { zoom == 0f },
      postAt = { deadline, action -> queued = deadline to action },
      retry = {
        assertTrue(reads.ready(now))
        retries++
        reads.started(now)
        reads.failed(now, allowRetry = false)
      },
    )
    fun failAndAdvance(beforeRetry: () -> Unit) {
      reads.reset()
      reads.started(now)
      reads.failed(now, allowRetry = true)
      val (deadline, action) = checkNotNull(queued)
      queued = null
      assertEquals(now + 64L, deadline)
      assertFalse(reads.ready(deadline - 1))
      now = deadline
      beforeRetry()
      action()
      assertNull(queued)
    }
    failAndAdvance {}
    assertEquals(1, retries)
    failAndAdvance { reads.reset() } // seek or detach
    failAndAdvance { reads.started(now) }
    failAndAdvance { zoom = 1f }
    assertFalse(reads.ready(now))
    assertEquals(1, retries)
    zoom = 0f
    assertTrue(reads.ready(now))
  }

  @Test fun optionalCropFallsBackOnTheSameFrameOnlyForIsolatedErrors() {
    fun draw(errors: List<Int>, throws: Boolean = false): Pair<Int, String> {
      val results = errors.iterator()
      var calls = ""
      val status = drawWithCropFallback(
        enabled = true,
        readError = { results.next() },
        drawCrop = {
          calls += "crop "
          if (throws) error("compile failed")
        },
        disableCrop = { _, _ -> calls += "disable " },
        drawFrame = { calls += "fit " },
      )
      return status to calls.trim()
    }
    val invalid = android.opengl.GLES20.GL_INVALID_OPERATION
    val oom = android.opengl.GLES20.GL_OUT_OF_MEMORY
    assertEquals(0 to "crop", draw(listOf(0, 0)))
    assertEquals(0 to "crop disable fit", draw(listOf(0, invalid, 0, 0)))
    assertEquals(0 to "crop disable fit", draw(listOf(0, 0, 0, 0), throws = true))
    assertEquals(invalid to "", draw(listOf(invalid)))
    assertEquals(oom to "crop", draw(listOf(0, oom)))
    assertEquals(oom to "crop disable", draw(listOf(0, invalid, oom)))
    assertEquals(invalid to "crop disable fit", draw(listOf(0, invalid, 0, invalid)))
  }

  @Test fun mpvFramingNeverTurnsOffProportionalRendering() {
    val vm = File(src, "PlayerViewModel.kt").readText()
    val sync = vm.substringAfter("private fun syncDynamicCrop()").substringBefore("fun setAutoCropBlackBars(")
    assertFalse(vm.contains("""setPropertyBoolean("keepaspect", false)"""))
    assertTrue(sync.contains("""setPropertyBoolean("keepaspect", true)"""))
    assertFalse(sync.contains("glsl-shaders"))
    assertTrue(sync.contains("setMpvAspectPanscanIfChanged(0.0)"))
    assertTrue(sync.contains("setMpvAspectOverrideIfChanged(null)"))
    val layout = File(src, "StretchAwarePlayerLayout.kt").readText()
    val guards = layout.substringBefore("PlaybackSession.setPropertyDouble(")
    assertTrue(guards.contains("playerPreferences.dynamicCrop.get() &&"))
    assertTrue(guards.contains("!MpvConfigOverridePolicy.ownsAny(MpvConfigControlledFeatures.DYNAMIC_CROP)"))
    assertTrue(guards.contains("MpvConfigOverridePolicy.ownsAny(MpvConfigControlledFeatures.VIDEO_ASPECT)"))
    val activity = File(src, "PlayerActivity.kt").readText()
    assertTrue(activity.contains("binding.player.scaleX = scale"))
    assertTrue(activity.contains("binding.player.scaleY = scale"))
    assertTrue(activity.contains("mpvFraming || AmbientRendererPolicy.usesFrameCapturedAmbient"))
  }

  @Test fun firstLockNeedsEvidenceThenKeepsTheWholeWidth() {
    val original = wide.clone()
    assertEquals(1f, observe(full), 0f)
    repeat(2) { assertEquals(1f, observe(wide), 0f) }
    assertEquals(wideScale, observe(wide), 0f)
    assertEquals(256f / 146, tracker.scale(3000, 1440), 0f)
    assertEquals(1f, tracker.scale(1080, 1080), 0f)
    assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    assertArrayEquals(original, wide)
  }

  @Test fun knownFormatsSwitchOnFirstDecisiveFrameWithoutIntermediateZoom() {
    repeat(4) { observe(mid) }
    assertEquals(4f / 3, tracker.scale(2400, 1440), 0f)
    repeat(4) { observe(wide) }
    assertEquals(1f, observe(full), 0f)
    observe(full)
    assertEquals(4f / 3, observe(mid), 0f)
    observe(mid)
    assertEquals(wideScale, observe(wide), 0f)
    observe(wide)
    assertEquals(1f, observe(full), 0f)
  }

  // The upper edge is lit mainly on the right, the lower one has only
  // scattered dim objects. Equally spaced probes can miss the highlights.
  private fun dimScene(inset: Int) = IntArray(80 * 256) { i ->
    val x = i % 80
    val y = i / 80
    val level = when {
      y < inset || y >= 256 - inset -> 0
      y < inset + 12 -> if (x in 43..69) 50 else 2
      y >= 244 - inset -> if (x in 2..4 || x in 37..40 || x in 67..68) 13 else 0
      x < 16 || x >= 66 -> if (y % 3 == 0) 48 else 15
      else -> 1
    }
    0xff000000.toInt() or (0x10101 * level)
  }

  @Test fun directNativeFindsDimBoundariesWithoutChangingMpvMeasurement() {
    for (inset in listOf(8, 10, 13, 14, 26, 32, 54, 66)) {
      val pixels = dimScene(inset)
      assertNull(detector.measure(pixels))
      assertEquals(inset, detector.measureDirect(pixels)?.inset)
      assertNull(detector.measure(pixels))
    }
    assertEquals(detector.measure(wide), detector.measureDirect(wide))
    assertNull(detector.measureDirect(dimScene(6)))
  }

  private fun dimSideLights(inset: Int) = IntArray(80 * 256) { i ->
    val x = i % 80
    val y = i / 80
    val lit = y in inset until 256 - inset && (x < 12 || x >= 68)
    val level = if (!lit) 0 else if (y % 3 == 0) 48 else 15
    0xff000000.toInt() or (0x10101 * level)
  }

  @Test fun directNativeDoesNotLearnDimSideLightsAsBars() {
    for (inset in listOf(8, 13, 26)) {
      val sideLights = dimSideLights(inset)
      val direct = LetterboxTracker(directNative = true)
      val ambiguous = detector.measureDirect(sideLights)
      repeat(6) { direct.observe(ambiguous) }
      assertEquals("inset=$inset", 1f, direct.scale(2400, 1440), 0f)
      val bars = detector.measureDirect(dimScene(inset))
      repeat(3) { direct.observe(bars) }
      assertEquals(256f / (256 - 2 * inset), direct.scale(2400, 1440), 0f)
      repeat(6) { direct.observe(ambiguous) }
      assertEquals(256f / (256 - 2 * inset), direct.scale(2400, 1440), 0f)
    }
  }

  @Test fun directNativeRejectsBrightSideLightsEvenWhenStandardEvidenceIsStrong() {
    val sideLights = frame { x, y -> y in 26..229 && (x < 20 || x >= 60) }
    val standard = LetterboxDetector.Evidence(26, strong = true)
    assertEquals(standard, detector.measure(sideLights))
    val direct = LetterboxTracker(directNative = true)
    repeat(3) { direct.observe(detector.measureDirect(sideLights)) }
    assertEquals(1f, direct.scale(2400, 1440), 0f)
    assertNull(detector.measureDirect(sideLights))
    assertEquals(standard, detector.measure(sideLights))
  }

  @Test fun directNativeAcceptsMiddleDetailAtEitherBoundaryAlone() {
    for (boundary in listOf(26..35, 220..229)) {
      val bright = frame { x, y ->
        y in 26..229 && (x < 20 || x >= 60 || (y in boundary && x in 35..39))
      }
      assertEquals(LetterboxDetector.Evidence(26, strong = true), detector.measureDirect(bright))

      val dim = dimSideLights(26)
      for (y in boundary) dim.fill(0xff0f0f0f.toInt(), y * 80 + 35, y * 80 + 40)
      assertNull(detector.measure(dim))
      assertEquals(LetterboxDetector.Evidence(26, strong = false), detector.measureDirect(dim))
    }
  }

  @Test fun directNativeReopensOnFirstDimFullFrameAndRecallsDimBars() {
    val direct = LetterboxTracker(directNative = true)
    val bars = checkNotNull(detector.measureDirect(dimScene(26)))
    fun zoom() = direct.scale(2400, 1440)
    repeat(2) {
      direct.observe(bars)
      assertEquals(1f, zoom(), 0f)
    }
    direct.observe(bars)
    val cropped = zoom()
    assertEquals(256f / 204, cropped, 0f)
    val open = detector.measureDirect(dimFullFrame())
    assertEquals(LetterboxDetector.Evidence(0, strong = false, clearEdges = true), open)
    direct.observe(open)
    assertEquals(1f, zoom(), 0f)
    direct.observe(open) // Settle the one-frame reversal guard.
    direct.observe(bars)
    assertEquals(cropped, zoom(), 0f)
    direct.reset()
    direct.observe(bars)
    assertEquals(1f, zoom(), 0f)
  }

  @Test fun clearEdgesCanRevealAnUnfamiliarRatioWithoutAnImmediateReversal() {
    val direct = LetterboxTracker(directNative = true)
    val scope = detector.measureDirect(wide)
    repeat(3) { direct.observe(scope) }
    val reveal = LetterboxDetector.Evidence(32, strong = false, clearEdges = true)
    direct.observe(reveal)
    repeat(20) {
      assertEquals(4f / 3, direct.scale(2400, 1440), 0f)
      direct.observe(scope)
      assertEquals(4f / 3, direct.scale(2400, 1440), 0f)
      direct.observe(reveal)
    }
  }

  @Test fun failedCopiesDoNotAgeTheDirectReversalGuard() {
    val direct = LetterboxTracker(directNative = true)
    val bars = detector.measureDirect(dimScene(26))
    repeat(3) { direct.observe(bars) }
    direct.observe(detector.measureDirect(full))
    repeat(5) { direct.observe(null, failed = true) }
    direct.observe(bars)
    assertEquals(1f, direct.scale(2400, 1440), 0f)
    repeat(3) { direct.observe(null) }
    assertEquals(1f, direct.scale(2400, 1440), 0f)
    direct.observe(bars)
    assertEquals(256f / 204, direct.scale(2400, 1440), 0f)
  }

  private fun dimFullFrame() = IntArray(80 * 256) { i ->
    val x = i % 80
    val y = i / 80
    val level = if (y < 13 || y >= 243) {
      if (x < 12 || x in 47..68) 15 else 2
    } else if (x < 15 || x > 63) 48 else 1
    0xff000000.toInt() or (0x10101 * level)
  }

  @Test fun directNativeRequiresDetailAtBothEdgesToOpenADimScene() {
    val dim = dimFullFrame()
    assertNull(detector.measure(dim))
    assertEquals(0, detector.measureDirect(dim)?.inset)
    dim.fill(0xff000000.toInt(), 243 * 80)
    assertNull(detector.measureDirect(dim))
  }

  @Test fun missingDataCancelsOnlyPendingChanges() {
    repeat(2) { observe(wide) }
    tracker.observe(null)
    assertEquals(1f, observe(wide), 0f)
    repeat(3) { observe(wide) }
    repeat(60) { tracker.observe(null) }
    assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    tracker.reset()
    assertEquals(1f, observe(wide), 0f)
  }

  @Test fun alternatingEvidenceAndEdgeNoiseCannotKeepToggling() {
    repeat(4) { observe(mid) }
    for (edge in listOf(31, 32, 34, 30, 33)) {
      assertEquals(4f / 3, observe(frame { _, y -> y in edge until 256 - edge }), 0f)
    }
    val scales = List(60) { observe(if (it % 2 == 0) full else mid) }
    assertEquals(1, scales.distinct().size)
    repeat(3) { observe(mid) }
    assertEquals(4f / 3, tracker.scale(2400, 1440), 0f)
  }

  @Test fun weakEvidenceRequiresConfirmationAndCannotSpanSeek() {
    repeat(4) { observe(wide) }
    val weak = LetterboxDetector.Evidence(0, false)
    tracker.observe(weak)
    tracker.interrupt()
    tracker.observe(weak)
    assertEquals(wideScale, tracker.scale(2400, 1440), 0f)
    tracker.observe(weak)
    assertEquals(1f, tracker.scale(2400, 1440), 0f)
  }

  @Test fun errorProneWideSceneNeverPumps() {
    val black = frame { _, _ -> false }
    val liftedBlack = IntArray(80 * 256) { 0xff101010.toInt() }
    val subtitles = frame { x, y -> y in 55..200 || (y in 212..217 && x in 12..64) }
    val logo = frame { x, y -> y in 55..200 || (y in 7..14 && x in 3..16) }
    val title = frame { x, y -> y in 104..152 && x in 20..60 }
    val stars = frame { x, y -> (x * 7129 + y * 173) % 97 == 1 }
    repeat(4) { observe(wide) }
    repeat(20) {
      for (f in listOf(wide, black, wide, liftedBlack, title, logo, stars, subtitles)) {
        assertEquals(wideScale, observe(f), 0f)
      }
    }
    assertEquals(1f, observe(full), 0f)
  }

  @Test fun ambiguousBordersNeverZoom() {
    val cases = listOf(
      frame { _, _ -> false },
      frame { x, y -> x in 20..60 && y in 55..200 },
      frame { x, y -> x in 25..55 && y in 50..205 && y % 15 < 5 },
      frame { x, y -> (x * 7129 + y * 173) % 97 == 1 },
      frame { _, y -> y in 10..215 },
      frame { _, y -> y in 55..59 || y in 196..200 },
    )
    for (sample in cases) {
      assertNull(detector.measure(sample))
      assertNull(detector.measureDirect(sample))
    }
  }

  @Test fun dolbyIdentifiedEvenWithHevcMimeOrMissingTransfer() {
    assertTrue(Media3FlowFormatPolicy.isDolbyVision("video/dolby-vision", ""))
    for (codec in listOf("dvhe.05.06", "DVH1.08.06", "dvav.01", "dva1", "dav1.10")) {
      assertTrue(Media3FlowFormatPolicy.isDolbyVision("video/hevc", codec))
    }
    assertFalse(Media3FlowFormatPolicy.isDolbyVision("video/hevc", "hvc1.2.4"))
  }

  @Test fun togglingCropLeavesTheDecoderAndVideoFiltersAlone() {
    val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
      .first { File(it, "app/src/main/java/app/infinity/mpvz").isDirectory }
    val src = File(root, "app/src/main/java/app/infinity/mpvz/ui/player")
    val engine = File(src, "NativeMedia3Engine.kt").readText()
    val toggle = engine.substringAfter("fun setDynamicCrop(").substringBefore("fun setVideoAspect(")
    assertFalse(toggle.contains("setVideoEffects("))
    assertFalse(toggle.contains("applyVideoFilters("))
    assertFalse(toggle.contains("setMediaItem("))
    assertFalse(toggle.contains("setVideoSurface("))
    assertFalse(toggle.contains("player.stop("))
    assertFalse(toggle.contains("player.prepare("))
    assertTrue(engine.contains("format.drmInitData == null"))
    assertTrue(engine.contains("canCrop && !inFlow"))
    val sink = File(src, "Media3FlowVideoSink.kt").readText()
    val selection = sink.substringAfter("internal fun supportsFormat(").substringBefore("\n    }")
    assertTrue(selection.contains("Media3FlowFormatPolicy.supportsSdrInterpolation("))
    assertFalse(selection.contains("dynamicCrop"))
  }
}
