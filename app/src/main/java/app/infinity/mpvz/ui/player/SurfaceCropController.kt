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

/**
 * No frame goes through this object on the way to the display. PixelCopy reads a
 * downscaled sample of the most recently queued buffer. Only the Android surface's
 * geometry can change. Direct output therefore trades exact cut timing for HDR fidelity.
 */
@UnstableApi
internal class SurfaceCropController(
  private val player: ExoPlayer? = null,
  private val applyScale: (Float) -> Unit,
) {
  private val main = Handler(Looper.getMainLooper())
  private val thread = HandlerThread("dynamic-crop")
  private val worker by lazy {
    thread.start()
    Handler(thread.looper)
  }
  private val detector = LetterboxDetector()
  private val tracker = LetterboxTracker()
  private var sampleEpoch = 0L
  private var copyFailures = 0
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
  private var nextSample = 0L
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

  fun onSeek() {
    sampleEpoch++
    nextSample = 0L
    copyFailures = 0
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
    val callback = VideoFrameMetadataListener { _, releaseTimeNs, _, _ ->
      // Media3 calls from the playback thread, sometimes ahead of presentation.
      val delayMs = ((releaseTimeNs - System.nanoTime()) / 1_000_000L).coerceIn(0L, 50L)
      main.postDelayed({ if (token == generation) sample() }, delayMs)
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

  // One readback in flight, triggered by presentation. No polling while paused.
  fun sample() {
    requestSample(allowRetry = true)
  }

  private fun requestSample(allowRetry: Boolean) {
    val target = view ?: return
    val output = surface ?: return
    val now = SystemClock.uptimeMillis()
    if (pending || now < nextSample || !output.isShown) return
    val w = pictureWidth(output)
    val h = output.height
    val maxWidth = target.width
    val source = output.holder.surface
    if (w <= 0 || h <= 0 || maxWidth <= w || !source.isValid) return
    // PixelCopy reads the original buffer, independently of the applied View scale.
    // Avoid feeding either the pillarboxes or the previous zoom back to detection.
    val rect = if (fittedAspect != null) {
      val frame = output.holder.surfaceFrame
      val bufferWidth = frame.width()
      val bufferHeight = frame.height()
      if (bufferWidth <= 0 || bufferHeight <= 0) return
      val side = ((output.width - w).toLong() * bufferWidth / (2L * output.width)).toInt()
      Rect(side, 0, bufferWidth - side, bufferHeight)
    } else null
    val token = generation
    val epoch = sampleEpoch
    pending = true
    nextSample = now + 25L
    worker.post {
      fun finish(result: LetterboxDetector.Evidence?, failed: Boolean = false) {
        main.post {
          pending = false
          if (token != generation || epoch != sampleEpoch ||
            w != pictureWidth(output) || h != output.height || maxWidth != target.width
          ) {
            // A paused seek may have delivered its only frame while this copy was pending.
            nextSample = 0L
            sample()
          } else {
            // Failed reads cannot prove that the bars disappeared. Retry quickly
            // after a transient miss, backing off on unsupported output surfaces.
            if (failed) {
              val deadline = SystemClock.uptimeMillis() + (64L shl copyFailures).coerceAtMost(1000L)
              nextSample = deadline
              copyFailures = (copyFailures + 1).coerceAtMost(4)
              // A paused frame has no next presentation. Retry it once unless a newer
              // request, seek or surface has superseded this read.
              if (allowRetry) {
                main.postAtTime({
                  if (token == generation && epoch == sampleEpoch && nextSample == deadline) {
                    requestSample(allowRetry = false)
                  }
                }, deadline)
              }
            } else {
              copyFailures = 0
            }
            tracker.observe(result)
            resize()
          }
        }
      }
      try {
        PixelCopy.request(source, rect, bitmap, { status ->
          if (status == PixelCopy.SUCCESS) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            finish(detector.measure(pixels))
          } else {
            finish(null, failed = true)
          }
        }, worker)
      } catch (_: IllegalArgumentException) {
        // Surface destroyed between checking isValid and requesting the copy.
        finish(null, failed = true)
      }
    }
  }
}
