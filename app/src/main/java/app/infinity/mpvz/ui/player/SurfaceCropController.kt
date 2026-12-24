package app.infinity.mpvz.ui.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.PlayerView

// time-pos notifications can coalesce while the main thread is busy, especially at 4x.
internal fun cropClockJump(deltaSeconds: Double, elapsedMs: Long, speed: Double?, paused: Boolean): Boolean {
  val rate = speed?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
  val expected = if (paused) 0.0 else elapsedMs.coerceAtLeast(0L) * rate / 1000.0
  return deltaSeconds < -0.1 || deltaSeconds > expected + 0.5
}

/** Keep the media baseline across a pause, but exclude paused time from expected playback. */
internal class CropPlaybackClock {
  private var lastTime: Double? = null
  private var lastUpdate = 0L
  private var paused = false

  fun onPauseChanged(value: Boolean, now: Long) {
    if (paused && !value) lastUpdate = now
    paused = value
  }

  fun advanced(seconds: Double, now: Long, speed: Double?): Boolean {
    val delta = seconds - (lastTime ?: seconds)
    val jump = cropClockJump(delta, now - lastUpdate, speed, paused)
    lastUpdate = now
    lastTime = seconds
    return jump
  }
}

/**
 * A new format can require three consecutive measurements. Two inconclusive
 * reads can break two runs of two, so allow up to nine copies, including misses.
 * Also bound wakeups when a busy or unavailable surface rejects requests.
 */
internal suspend fun refreshCropAfterZoom(
  paused: () -> Boolean,
  sample: () -> Boolean,
  validStreak: () -> Int,
  recover: () -> Unit,
  waitForRead: suspend (Long) -> Unit,
) {
  var accepted = 0
  for (attempt in 1..18) {
    if (sample()) accepted++
    if (!paused()) return
    waitForRead(128L)
    if (!paused()) return
    if (validStreak() >= 3) return
    if (accepted == 9) break
  }
  // One last chance after the maximum read backoff. Only corroborate a
  // successful retry. Never poll a continuously failing surface indefinitely.
  // One or two slow successes can also exhaust the wakeup budget.
  waitForRead(MAX_READ_BACKOFF_MS)
  if (paused() && validStreak() < 3) recover()
}

// Confirmation follows successful completions, even if a copy takes seconds.
// A failed or stalled copy produces no callback and no further wakeups.
internal fun recoverPausedCrop(
  eligible: () -> Boolean,
  request: (onCopied: () -> Unit) -> Unit,
  postNext: (() -> Unit) -> Unit,
) {
  fun read(remaining: Int) {
    if (!eligible()) return
    request {
      if (remaining > 1 && eligible()) postNext { read(remaining - 1) }
    }
  }
  read(3)
}

private const val MAX_READ_BACKOFF_MS = 1000L

/** Main-thread timing of surface reads. A retry never schedules a second retry. */
internal class CropReadSchedule(
  private val eligible: () -> Boolean,
  private val postAt: (Long, () -> Unit) -> Unit,
  private val retry: () -> Unit,
) {
  private var deadline = 0L
  private var failures = 0
  private var revision = 0L

  fun reset() {
    revision++
    deadline = 0L
    failures = 0
  }

  fun ready(now: Long) = now >= deadline && eligible()

  fun started(now: Long) {
    revision++
    deadline = now + 25L
  }

  fun succeeded() {
    failures = 0
  }

  fun failed(now: Long, allowRetry: Boolean) {
    deadline = now + (64L shl failures).coerceAtMost(MAX_READ_BACKOFF_MS)
    failures = (failures + 1).coerceAtMost(4)
    if (!allowRetry) return
    val token = revision
    postAt(deadline) {
      // Both a seek and a detach reset this schedule. A normal read can also win the race.
      if (revision == token && eligible()) retry()
    }
  }
}

/**
 * No frame goes through this object on the way to the display. PixelCopy reads a
 * downscaled sample of the most recently queued buffer. Only the Android surface's
 * geometry can change. Direct output therefore trades exact cut timing for HDR fidelity.
 */
@UnstableApi
internal class SurfaceCropController(
  private val player: ExoPlayer? = null,
  private val eligible: () -> Boolean = { true },
  private val applyScale: (Float) -> Unit,
) {
  private val main = Handler(Looper.getMainLooper())
  private val thread = HandlerThread("dynamic-crop")
  private val worker by lazy {
    thread.start()
    Handler(thread.looper)
  }
  private val detector = LetterboxDetector()
  private val tracker = LetterboxTracker(directNative = player != null)
  @Volatile private var sampleEpoch = 0L
  private val refresh = PausedRefresh(
    requestSample = ::requestSample,
    pending = { pending },
    eligible = eligible,
    postNext = { next -> main.postDelayed({ next() }, 128L) },
  )
  private val reads = CropReadSchedule(
    eligible,
    postAt = { deadline, retry -> main.postAtTime({ retry() }, deadline) },
    retry = { requestSample(allowRetry = false) },
  )
  private val pixels by lazy { IntArray(LetterboxDetector.WIDTH * LetterboxDetector.HEIGHT) }
  private val bitmap by lazy {
    Bitmap.createBitmap(LetterboxDetector.WIDTH, LetterboxDetector.HEIGHT, Bitmap.Config.ARGB_8888)
  }
  private var view: View? = null
  // mpv renders its own side bars into the output buffer. Media3's SurfaceView
  // already has the source aspect, and is centered by its parent.
  private var fittedAspect: Double? = null
  private var surface: SurfaceView? = null
  private var listener: VideoFrameMetadataListener? = null
  private var generation = 0L
  private var pending = false
  private var scale = 1f
  private var released = false
  private val layout = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
    if (r - l != oldR - oldL || b - t != oldB - oldT) {
      // Layout is not evidence that the video switched aspect ratio.
      resize()
      sample()
    }
  }

  private fun pictureWidth(output: SurfaceView): Int =
    fittedAspect?.let { fittedVideoWidth(output.width, output.height, it) } ?: output.width

  private fun resize() {
    val width = view?.width ?: return
    val output = surface ?: return
    if (width > 0 && output.width > 0 && output.height > 0) {
      updateScale(tracker.scale(width, pictureWidth(output)))
    }
  }

  fun attachMpv(output: SurfaceView, displayAspect: Double) {
    check(player == null)
    if (released) return
    detach()
    fittedAspect = displayAspect
    view = output
    surface = output
    output.addOnLayoutChangeListener(layout)
    sample()
  }

  /** Main-thread owner of the paused read callbacks. At most one copy can be pending. */
  internal class PausedRefresh(
    private val requestSample: (Boolean) -> Boolean,
    private val pending: () -> Boolean,
    private val eligible: () -> Boolean,
    private val postNext: (() -> Unit) -> Unit,
  ) {
    private var validStreak = 0
    private var onCopied: (() -> Unit)? = null

    suspend fun start(paused: () -> Boolean, waitForRead: suspend (Long) -> Unit) {
      refreshCropAfterZoom(
        paused = paused,
        sample = { requestSample(!paused()) },
        validStreak = { validStreak },
        recover = {
          recoverPausedCrop(
            eligible = { paused() && eligible() && validStreak < 3 },
            request = { success ->
              if (pending() || requestSample(false)) onCopied = success
            },
            postNext = postNext,
          )
        },
        waitForRead = waitForRead,
      )
    }

    fun finish(result: LetterboxDetector.Evidence?, failed: Boolean) {
      val callback = onCopied
      onCopied = null
      validStreak = if (result == null) 0 else (validStreak + 1).coerceAtMost(3)
      // Dark or ambiguous pixels are a successful copy, even without crop evidence.
      if (!failed) callback?.invoke()
    }

    fun reset() {
      onCopied = null
      validStreak = 0
    }
  }

  suspend fun refreshAfterZoom(paused: () -> Boolean, waitForRead: suspend (Long) -> Unit) {
    val epoch = sampleEpoch
    refresh.start({ epoch == sampleEpoch && paused() }, waitForRead)
  }

  fun onSeek() {
    sampleEpoch++
    refresh.reset()
    reads.reset()
    tracker.interrupt()
  }

  fun attach(target: PlayerView) {
    val player = checkNotNull(player)
    if (released) return
    val output = target.videoSurfaceView as? SurfaceView ?: return detach()
    if (view === target && surface === output) {
      sample()
      return
    }
    detach()
    view = target
    surface = output
    output.addOnLayoutChangeListener(layout)
    target.addOnLayoutChangeListener(layout)
    val token = generation
    val afterRender = Handler(player.playbackLooper)
    val callback = VideoFrameMetadataListener { _, _, _, _ ->
      val epoch = sampleEpoch
      // Media3 notifies before releasing the buffer. Let the render call
      // return, then give the producer a short head start on queueing it.
      // PixelCopy has no presentation timestamp, so cut timing is best effort.
      afterRender.post {
        main.postDelayed({
          if (token == generation && epoch == sampleEpoch) sample()
        }, 3L)
      }
    }
    listener = callback
    player.setVideoFrameMetadataListener(callback)
    sample()
  }

  fun detach() {
    generation++
    listener?.let { player?.clearVideoFrameMetadataListener(it) }
    listener = null
    surface?.removeOnLayoutChangeListener(layout)
    view?.removeOnLayoutChangeListener(layout)
    fittedAspect = null
    view = null
    surface = null
    onSeek()
    tracker.reset()
    updateScale(1f)
  }

  fun release() {
    detach()
    released = true
    if (thread.isAlive) thread.quitSafely()
  }

  private fun updateScale(value: Float) {
    if (scale == value) return
    scale = value
    applyScale(value)
  }

  // True only when a read was accepted. At most one readback can be in flight.
  fun sample(): Boolean = requestSample(allowRetry = true)

  private fun requestSample(allowRetry: Boolean): Boolean {
    val target = view ?: return false
    val output = surface ?: return false
    val now = SystemClock.uptimeMillis()
    if (pending || !reads.ready(now) || !output.isShown) return false
    val w = pictureWidth(output)
    val h = output.height
    val maxWidth = target.width
    val source = output.holder.surface
    if (w <= 0 || h <= 0 || maxWidth <= w || !source.isValid) return false
    // PixelCopy reads the original buffer, independently of the applied View scale.
    // Avoid feeding either the pillarboxes or the previous zoom back to detection.
    val rect = if (fittedAspect != null) {
      val frame = output.holder.surfaceFrame
      val bufferWidth = frame.width()
      val bufferHeight = frame.height()
      if (bufferWidth <= 0 || bufferHeight <= 0) return false
      val side = ((output.width - w).toLong() * bufferWidth / (2L * output.width)).toInt()
      Rect(side, 0, bufferWidth - side, bufferHeight)
    } else null
    val token = generation
    val epoch = sampleEpoch
    pending = true
    reads.started(now)
    worker.post {
      fun finish(result: LetterboxDetector.Evidence?, failed: Boolean = false) {
        main.post {
          pending = false
          if (token != generation || epoch != sampleEpoch ||
            w != pictureWidth(output) || h != output.height || maxWidth != target.width
          ) {
            // A paused seek may have delivered its only frame while this copy was pending.
            reads.reset()
            if (!sample()) refresh.reset()
          } else if (eligible()) {
            // A pinch may also have started while PixelCopy was in flight.
            if (failed) reads.failed(SystemClock.uptimeMillis(), allowRetry) else reads.succeeded()
            tracker.observe(result, failed = failed)
            refresh.finish(result, failed)
            resize()
          } else {
            refresh.reset()
          }
        }
      }
      try {
        PixelCopy.request(source, rect, bitmap, { status ->
          if (status == PixelCopy.SUCCESS) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            finish(if (player != null) detector.measureDirect(pixels) else detector.measure(pixels))
          } else {
            finish(null, failed = true)
          }
        }, worker)
      } catch (_: IllegalArgumentException) {
        // Surface destroyed between checking isValid and requesting the copy.
        finish(null, failed = true)
      }
    }
    return true
  }
}
