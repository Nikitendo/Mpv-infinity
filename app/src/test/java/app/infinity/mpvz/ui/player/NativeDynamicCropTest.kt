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
      .substringAfter("fun finish(").substringBefore("tracker.observe(result)")
    val stale = finish.substringAfter("pending = false", "").substringAfter("epoch != sampleEpoch", "")
      .substringBefore("} else")
    assertTrue(stale.substringAfter("nextSample = 0L", "").contains("sample()"))
  }

  @Test fun failedReadSchedulesOnlyOneRetryForTheCurrentFrame() {
    val controller = File(src, "SurfaceCropController.kt").readText()
    val retry = controller.substringAfter("if (allowRetry)", "").substringBefore("}, deadline)")
    assertTrue(controller.contains("requestSample(allowRetry = true)"))
    assertTrue(retry.contains("main.postAtTime("))
    assertTrue(retry.contains("token == generation && epoch == sampleEpoch && nextSample == deadline"))
    assertTrue(retry.contains("requestSample(allowRetry = false)"))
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
    for (sample in cases) assertNull(detector.measure(sample))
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
