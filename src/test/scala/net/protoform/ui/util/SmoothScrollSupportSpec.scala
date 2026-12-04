package net.protoform.ui.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SmoothScrollSupportSpec extends AnyFlatSpec with Matchers {

  "ScrollMomentumState" should "track gesture velocity and smoothly decay to zero" in {
    val state = new ScrollMomentumState()
    state.onGestureStarted()
    state.onScrollDelta(0.0, -24.0, isInertia = false, nowNanos = 1_000_000_000L)
    state.onScrollDelta(0.0, -24.0, isInertia = false, nowNanos = 1_016_000_000L)

    state.onGestureFinished() shouldBe true
    state.hasVelocity shouldBe true
    state.currentVelocityY should be < -500.0

    var totalMoved = 0.0
    var steps = 0
    while (state.hasVelocity && steps < 200) {
      val (_, dy) = state.step(0.016)
      totalMoved += dy
      steps += 1
    }

    state.hasVelocity shouldBe false
    steps should be > 10
    steps should be < 200
    totalMoved should be < -100.0
  }

  it should "not start synthetic momentum when native OS inertia events are already arriving" in {
    val state = new ScrollMomentumState()
    state.onGestureStarted()
    state.onScrollDelta(0.0, -20.0, isInertia = false, nowNanos = 1_000_000_000L)
    state.onScrollDelta(0.0, -10.0, isInertia = true, nowNanos = 1_016_000_000L)

    state.sawNativeInertia shouldBe true
    state.onGestureFinished() shouldBe false
    state.hasVelocity shouldBe false
  }

  it should "immediately reverse velocity when scroll direction reverses" in {
    val state = new ScrollMomentumState()
    state.onGestureStarted()
    state.onScrollDelta(0.0, -30.0, isInertia = false, nowNanos = 1_000_000_000L)
    state.currentVelocityY should be < 0.0

    state.onScrollDelta(0.0, 25.0, isInertia = false, nowNanos = 1_016_000_000L)
    state.currentVelocityY should be > 0.0
  }

  it should "stop immediately when stop() is called" in {
    val state = new ScrollMomentumState()
    state.onGestureStarted()
    state.onScrollDelta(10.0, -30.0, isInertia = false, nowNanos = 1_000_000_000L)
    state.hasVelocity shouldBe true

    state.stop()
    state.hasVelocity shouldBe false
    state.step(0.016) shouldBe ((0.0, 0.0))
  }
}
