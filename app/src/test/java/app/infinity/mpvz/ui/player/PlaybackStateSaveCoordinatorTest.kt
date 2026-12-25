/*
 * SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
 *
 * Copyright (c) 2026 ZHINFINITY. Mpv∞ Covered Code.
 * See LICENSE for terms.
 */
package app.infinity.mpvz.ui.player

import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test

class PlaybackStateSaveCoordinatorTest {
  @Test
  fun reattachAdoptsParkedOrVisibleZoomOnlyFromTheActiveItem() {
    val coordinator = PlaybackStateSaveCoordinator
    val original = coordinator.manualCropZoom
    try {
      val session = PlaybackSessionState(
        phase = PlaybackPhase.BACKGROUND, generation = 9L, activeGeneration = 9L,
        currentItem = PlaybackItem("episode", "file:///episode.mkv"),
      )
      val parked = ManualCropZoom(9L, "episode", 0.75f, 0f, "Custom" to 1.85f)
      for (saved in listOf(parked, parked.copy(visibleZoom = 0.75f))) {
        coordinator.manualCropZoom = saved
        assertEquals(saved, coordinator.activeCropZoom(session, 9L, "episode"))
        val seeking = session.copy(phase = PlaybackPhase.LOADING)
        assertEquals(saved, coordinator.activeCropZoom(seeking, 9L, "episode"))
        assertEquals(null, coordinator.activeCropZoom(seeking.copy(activeGeneration = 0L), 9L, "episode"))
        assertEquals(null, coordinator.activeCropZoom(session.copy(activeGeneration = 8L), 9L, "episode"))
        assertEquals(null, coordinator.activeCropZoom(session.copy(generation = 10L), 9L, "episode"))
        assertEquals(null, coordinator.activeCropZoom(session.copy(currentItem = null), 9L, "episode"))
        assertEquals(null, coordinator.activeCropZoom(session, 9L, "other"))
      }
    } finally {
      coordinator.manualCropZoom = original
    }
  }

  @Test
  fun restartCarriesOnlyMatchingZoomBeforeTheSurfaceIsRestored() {
    val coordinator = PlaybackStateSaveCoordinator
    val original = coordinator.manualCropZoom
    try {
      val saved = ManualCropZoom(7L, "episode", 0.75f)
      coordinator.manualCropZoom = saved
      coordinator.carryManualCropZoom(7L, 8L, "other")
      coordinator.carryManualCropZoom(6L, 8L, "episode")
      coordinator.carryManualCropZoom(7L, 6L, "episode")
      assertEquals(saved, coordinator.manualCropZoom)
      coordinator.carryManualCropZoom(7L, 9L, "episode")
      assertEquals(0.75f, matchingCropZoom(9L, "episode", coordinator.manualCropZoom)?.zoom)
      assertEquals(null, matchingCropZoom(7L, "episode", coordinator.manualCropZoom)?.zoom)
      coordinator.manualCropZoom = ManualCropZoom(9L, "episode", 0f)
      coordinator.carryManualCropZoom(7L, 10L, "episode")
      assertEquals(0f, matchingCropZoom(9L, "episode", coordinator.manualCropZoom)?.zoom)
      coordinator.carryManualCropZoom(9L, 10L, "episode")
      assertEquals(0f, matchingCropZoom(10L, "episode", coordinator.manualCropZoom)?.zoom)
      assertEquals(null, matchingCropZoom(9L, "episode", coordinator.manualCropZoom))
    } finally {
      coordinator.manualCropZoom = original
    }
  }

  @Test
  fun aDelayedGestureCannotUndoTheRestartHandoff() {
    val coordinator = PlaybackStateSaveCoordinator
    val original = coordinator.manualCropZoom
    try {
      val saved = ManualCropZoom(7L, "episode", 0.75f, 0f, "Fit" to 1.85f)
      val edited = saved.copy(zoom = 0.8f)
      coordinator.manualCropZoom = saved
      coordinator.rememberManualCropZoom(edited)
      coordinator.carryManualCropZoom(7L, 9L, "episode")
      coordinator.rememberManualCropZoom(saved)
      assertEquals(edited.copy(generation = 9L), coordinator.manualCropZoom)
      val current = saved.copy(generation = 9L, zoom = 0f)
      coordinator.rememberManualCropZoom(current)
      coordinator.carryManualCropZoom(7L, 10L, "episode")
      assertEquals(current, coordinator.manualCropZoom)
    } finally {
      coordinator.manualCropZoom = original
    }
  }

  @Test
  fun concurrentWriterWaitsForSuspendedDatabaseWrite() = runBlocking {
    val media = "concurrent-${PlaybackStateSaveCoordinator.nextSequence()}"
    val first = PlaybackStateSaveCoordinator.nextSequence()
    val second = PlaybackStateSaveCoordinator.nextSequence()
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val writes = mutableListOf<String>()
    val firstJob = launch {
      PlaybackStateSaveCoordinator.persistIfNewest(media, first) {
        writes += "first-start"
        entered.complete(Unit)
        release.await()
        writes += "first-end"
      }
    }
    entered.await()
    val secondJob = launch {
      PlaybackStateSaveCoordinator.persistIfNewest(media, second) { writes += "second" }
    }
    release.complete(Unit)
    firstJob.join()
    secondJob.join()
    assertEquals(listOf("first-start", "first-end", "second"), writes)
  }
  @Test
  fun lateOldSaveIsRejectedAfterNewSaveStartsFirst() = runBlocking {
    val media = "late-old-${PlaybackStateSaveCoordinator.nextSequence()}"
    val old = PlaybackStateSaveCoordinator.nextSequence()
    val newest = PlaybackStateSaveCoordinator.nextSequence()
    val writes = CopyOnWriteArrayList<Long>()

    assertTrue(
      PlaybackStateSaveCoordinator.persistIfNewest(media, newest) { writes += newest },
    )
    assertFalse(
      PlaybackStateSaveCoordinator.persistIfNewest(media, old) { writes += old },
    )
    assertEquals(listOf(newest), writes.toList())
  }

  @Test
  fun orderedWritersRunInSequenceOrderAndEachWriteIsSerialized() = runBlocking {
    val media = "ordered-${PlaybackStateSaveCoordinator.nextSequence()}"
    val first = PlaybackStateSaveCoordinator.nextSequence()
    val second = PlaybackStateSaveCoordinator.nextSequence()
    val writes = mutableListOf<Long>()

    assertTrue(PlaybackStateSaveCoordinator.persistIfNewest(media, first) { writes += first })
    assertTrue(PlaybackStateSaveCoordinator.persistIfNewest(media, second) { writes += second })
    assertEquals(listOf(first, second), writes)
  }

  @Test
  fun sequencesAreTrackedSeparatelyPerMedia() = runBlocking {
    val firstMedia = "first-${PlaybackStateSaveCoordinator.nextSequence()}"
    val secondMedia = "second-${PlaybackStateSaveCoordinator.nextSequence()}"
    val newer = PlaybackStateSaveCoordinator.nextSequence()
    val older = newer - 1

    assertTrue(PlaybackStateSaveCoordinator.persistIfNewest(firstMedia, newer) {})
    assertTrue(PlaybackStateSaveCoordinator.persistIfNewest(secondMedia, older) {})
  }
}
