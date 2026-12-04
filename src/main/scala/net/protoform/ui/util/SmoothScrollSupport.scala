package net.protoform.ui.util

import javafx.animation.AnimationTimer
import javafx.scene.Node
import javafx.scene.control.ScrollPane
import javafx.scene.input.{KeyEvent, MouseEvent, ScrollEvent}
import org.fxmisc.flowless.VirtualizedScrollPane

/**
 * Pure physics state for inertia-aware smooth/momentum scrolling.
 * Tracks gesture velocity and decelerates via exponential friction decay
 * when the OS/control does not provide native inertia events.
 */
final class ScrollMomentumState(
  val friction: Double = ScrollMomentumState.DefaultFriction,
  val stopThresholdPxPerSec: Double = ScrollMomentumState.DefaultStopThreshold,
  val maxVelocityPxPerSec: Double = ScrollMomentumState.DefaultMaxVelocity
) {
  private var velocityX: Double = 0.0
  private var velocityY: Double = 0.0
  private var lastEventNanos: Long = 0L
  private var nativeInertiaSeen: Boolean = false
  private var gestureActive: Boolean = false

  def currentVelocityX: Double = velocityX
  def currentVelocityY: Double = velocityY
  def sawNativeInertia: Boolean = nativeInertiaSeen
  def isGestureActive: Boolean = gestureActive

  def hasVelocity: Boolean =
    Math.abs(velocityX) >= stopThresholdPxPerSec || Math.abs(velocityY) >= stopThresholdPxPerSec

  def onGestureStarted(): Unit = {
    gestureActive = true
    nativeInertiaSeen = false
    velocityX = 0.0
    velocityY = 0.0
    lastEventNanos = 0L
  }

  def onScrollDelta(dx: Double, dy: Double, isInertia: Boolean, nowNanos: Long): Unit = {
    if (isInertia) {
      nativeInertiaSeen = true
      velocityX = 0.0
      velocityY = 0.0
      lastEventNanos = nowNanos
      return
    }

    val dtSec =
      if (lastEventNanos <= 0L) 0.016
      else clamp((nowNanos - lastEventNanos) / 1e9, 0.004, 0.08)
    lastEventNanos = nowNanos

    val instVx = clamp(dx / dtSec, -maxVelocityPxPerSec, maxVelocityPxPerSec)
    val instVy = clamp(dy / dtSec, -maxVelocityPxPerSec, maxVelocityPxPerSec)

    // Instant direction-change responsiveness
    velocityX =
      if (velocityX != 0.0 && Math.signum(instVx) != 0.0 && Math.signum(instVx) != Math.signum(velocityX)) instVx
      else 0.55 * instVx + 0.45 * velocityX

    velocityY =
      if (velocityY != 0.0 && Math.signum(instVy) != 0.0 && Math.signum(instVy) != Math.signum(velocityY)) instVy
      else 0.55 * instVy + 0.45 * velocityY
  }

  def onGestureFinished(): Boolean = {
    gestureActive = false
    !nativeInertiaSeen && hasVelocity
  }

  /**
   * Advances momentum physics by `dtSeconds`, returning pixel deltas `(dx, dy)` to apply.
   */
  def step(dtSeconds: Double): (Double, Double) = {
    if (!hasVelocity || dtSeconds <= 0.0) {
      stop()
      return (0.0, 0.0)
    }
    val clampedDt = Math.min(dtSeconds, 0.05)
    val dx = velocityX * clampedDt
    val dy = velocityY * clampedDt
    val decay = Math.exp(-friction * clampedDt)
    velocityX *= decay
    velocityY *= decay
    if (Math.abs(velocityX) < stopThresholdPxPerSec) velocityX = 0.0
    if (Math.abs(velocityY) < stopThresholdPxPerSec) velocityY = 0.0
    (dx, dy)
  }

  def stop(): Unit = {
    velocityX = 0.0
    velocityY = 0.0
    gestureActive = false
  }

  private def clamp(v: Double, min: Double, max: Double): Double =
    Math.max(min, Math.min(max, v))
}

object ScrollMomentumState {
  val DefaultFriction: Double = 5.5
  val DefaultStopThreshold: Double = 18.0
  val DefaultMaxVelocity: Double = 6500.0
}

/**
 * Installs macOS-style inertial/momentum scrolling on JavaFX `ScrollPane`s and
 * RichTextFX `VirtualizedScrollPane`s without fighting native OS inertia when present.
 */
object SmoothScrollSupport {

  @volatile var enabled: Boolean = true

  def install(scrollPane: ScrollPane): Unit = {
    installCore(
      target = scrollPane,
      applyPixels = (dx, dy) => {
        val content = scrollPane.getContent
        val viewport = scrollPane.getViewportBounds
        if (content != null && viewport != null) {
          val bounds = content.getBoundsInLocal
          val maxScrollY = bounds.getHeight - viewport.getHeight
          if (maxScrollY > 1.0 && Math.abs(dy) > 0.01) {
            val nextV = clamp01(scrollPane.getVvalue - (dy / maxScrollY))
            scrollPane.setVvalue(nextV)
          }
          val maxScrollX = bounds.getWidth - viewport.getWidth
          if (maxScrollX > 1.0 && Math.abs(dx) > 0.01) {
            val nextH = clamp01(scrollPane.getHvalue - (dx / maxScrollX))
            scrollPane.setHvalue(nextH)
          }
        }
      }
    )
  }

  def install[V <: javafx.scene.layout.Region with org.fxmisc.flowless.Virtualized](vsp: VirtualizedScrollPane[V]): Unit = {
    installCore(
      target = vsp,
      applyPixels = (dx, dy) => {
        if (Math.abs(dy) > 0.01) {
          vsp.scrollYBy(-dy)
        }
        if (Math.abs(dx) > 0.01) {
          vsp.scrollXBy(-dx)
        }
      }
    )
  }

  private def installCore(target: Node, applyPixels: (Double, Double) => Unit): Unit = {
    val state = new ScrollMomentumState()
    var lastFrameNanos = 0L
    var running = false
    // Track short idle delay after non-gesture scroll events (e.g., macOS trackpads or wheels that omit SCROLL_FINISHED)
    var lastNonGestureScrollNanos = 0L
    val coastDelayNanos = 45_000_000L // 45ms

    var timer: AnimationTimer = null

    def startCoast(): Unit = {
      if (!running && enabled && timer != null) {
        running = true
        lastFrameNanos = 0L
        timer.start()
      }
    }

    def stopCoast(): Unit = {
      if (running && timer != null) {
        running = false
        timer.stop()
      }
      lastFrameNanos = 0L
      lastNonGestureScrollNanos = 0L
      state.stop()
    }

    timer = new AnimationTimer() {
      override def handle(now: Long): Unit = {
        if (!enabled || state.sawNativeInertia) {
          stopCoast()
          return
        }
        // Wait briefly for either another scroll event or SCROLL_FINISHED before coasting
        if (state.isGestureActive) {
          lastFrameNanos = now
          return
        }
        if (lastNonGestureScrollNanos > 0L && (now - lastNonGestureScrollNanos) < coastDelayNanos) {
          lastFrameNanos = now
          return
        }
        if (lastFrameNanos <= 0L) {
          lastFrameNanos = now
          return
        }
        val dtSec = (now - lastFrameNanos) / 1e9
        lastFrameNanos = now
        val (dx, dy) = state.step(dtSec)
        if (dx != 0.0 || dy != 0.0) {
          applyPixels(dx, dy)
        }
        if (!state.hasVelocity) {
          stopCoast()
        }
      }
    }

    target.addEventFilter(ScrollEvent.SCROLL_STARTED, (_: ScrollEvent) => {
      if (enabled) {
        if (running) {
          running = false
          timer.stop()
        }
        lastNonGestureScrollNanos = 0L
        state.onGestureStarted()
      }
    })

    target.addEventFilter(ScrollEvent.SCROLL, (ev: ScrollEvent) => {
      if (enabled) {
        val now = System.nanoTime()
        state.onScrollDelta(ev.getDeltaX, ev.getDeltaY, ev.isInertia, now)
        if (ev.isInertia) {
          if (running) {
            running = false
            timer.stop()
          }
        } else if (!state.isGestureActive && state.hasVelocity) {
          lastNonGestureScrollNanos = now
          startCoast()
        }
      }
    })

    target.addEventFilter(ScrollEvent.SCROLL_FINISHED, (_: ScrollEvent) => {
      if (enabled) {
        lastNonGestureScrollNanos = 0L
        if (state.onGestureFinished()) {
          startCoast()
        } else {
          stopCoast()
        }
      }
    })

    target.addEventFilter(MouseEvent.MOUSE_PRESSED, (_: MouseEvent) => stopCoast())
    target.addEventFilter(KeyEvent.KEY_PRESSED, (_: KeyEvent) => stopCoast())
  }

  private def clamp01(v: Double): Double =
    Math.max(0.0, Math.min(1.0, v))
}
