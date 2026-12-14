package app.tubehaus.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tubehaus.engine.Caption
import app.tubehaus.engine.Stream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** < and > pressed quickly: each press is a step, also while the player still reports the speed from before */
class SpeedKeysTest {
    private val up: (Float) -> Float = { speedKeyStep(it, 1) }
    private val down: (Float) -> Float = { speedKeyStep(it, -1) }

    /** a step with nothing else setting a speed meanwhile, unless [sets] says so */
    private fun ask(playing: Float, last: SpeedAsk?, nowMs: Long, step: (Float) -> Float, sets: Long = last?.sets ?: 0L) =
        nextSpeedAsk(playing, last, nowMs, sets, step)

    /** presses [n] times, [gapMs] apart, while the player reports [playing] (by press) */
    private fun presses(n: Int, step: (Float) -> Float, gapMs: Long = 120, start: SpeedAsk? = null, playing: (Int) -> Float): List<Float> {
        var a = start
        return (0 until n).map { i ->
            ask(playing(i), a, 1_000_000L + i * gapMs, step).also { a = it }.speed
        }
    }

    @Test fun quickPressesEachStepWhileThePlayerLags() {
        // the player still says 1.5x at every press: was 1.75x four times
        assertEquals(listOf(1.75f, 2f, 2.5f, 3f), presses(4, up) { 1.5f })
        assertEquals(listOf(1.75f, 1.5f, 1.25f, 1f), presses(4, down) { 2f })
    }

    @Test fun quickPressesEachStepWhenThePlayerReportsAnEarlierStep() {
        // the player's poll may put back a speed from a step or two before
        val seen = listOf(1f, 1.25f, 1f, 1.5f)
        assertEquals(listOf(1.25f, 1.5f, 1.75f, 2f), presses(4, up) { seen[it] })
    }

    @Test fun aSinglePressStepsOnce() {
        assertEquals(1.25f, ask(1f, null, 0, up).speed)
        assertEquals(0.75f, ask(1f, null, 0, down).speed)
        // and a press after the player caught up goes on from there
        val a = ask(1f, null, 0, up)
        assertEquals(1.5f, ask(1.25f, a, 120, up).speed)
    }

    @Test fun aSpeedSetElsewhereIsWhereTheNextPressStarts() {
        val a = ask(1.5f, ask(1.5f, null, 0, up), 120, up)
        assertEquals(2f, a.speed)
        // the menu put 1.25x meanwhile (not one of the run's own)
        assertEquals(1.5f, ask(1.25f, a, 300, up, sets = a.sets + 1).speed)
        assertEquals(1f, ask(1.25f, a, 300, down, sets = a.sets + 1).speed)
        // a TV's own remote put it there (no speed set here): not one of the run's own either
        assertEquals(1.5f, ask(1.25f, a, 300, up).speed)
        // 3x from another device
        assertEquals(4f, ask(3f, a, 300, up).speed)
    }

    @Test fun aSpeedSetElsewhereEndsTheRunAlsoWhenItWasOneOfTheRuns() {
        // '>' at 1x, then the menu's Normal (1x, a speed the run went through) and '>' again: 1.25x, not 1.5x
        val a = ask(1f, null, 0, up)
        assertEquals(1.25f, ask(1f, a, 800, up, sets = a.sets + 1).speed)
        // while nothing else set one, the same report is still the player catching up
        assertEquals(1.5f, ask(1f, a, 800, up).speed)
    }

    @Test fun theSpeedButtonsClickIsAStepToo() {
        // '>>' to 1.5x, a click on the speed button (1x) and '>' at once, the player still at 1.5x: 1.25x
        val b = ask(1f, ask(1f, null, 0, up), 60, up)
        assertEquals(1.5f, b.speed)
        val click = ask(1.25f, b, 200, { 1f })
        assertEquals(1.25f, ask(1.5f, click, 260, up).speed)
    }

    @Test fun aRunEndsAfterAWhile() {
        val a = ask(1.5f, null, 0, up)
        // long after, the player's 1.5x was chosen anew (the menu put it back): the step starts there
        assertEquals(1.75f, ask(1.5f, a, SPEED_CATCH_UP_MS + 1, up).speed)
        // a clock that went back doesn't keep a run going
        assertEquals(1.75f, ask(1.5f, a, -5, up).speed)
    }

    @Test fun theEndsHold() {
        assertEquals(listOf(4f, 4f, 4f), presses(3, up) { 3f })
        assertEquals(listOf(0.25f, 0.25f), presses(2, down) { 0.5f })
        // and from the end it steps back at once
        val top = ask(4f, null, 0, up)
        assertEquals(3f, ask(4f, top, 100, down).speed)
    }

    @Test fun keyStepFromASpeedBetweenSteps() {
        assertEquals(1.5f, speedKeyStep(1.1f, 1))
        assertEquals(1f, speedKeyStep(1.1f, -1))
        assertEquals(4f, speedKeyStep(5f, 1))
    }

    @Test fun wheelNotchesEachStepWhileThePlayerLags() {
        val got = presses(3, { wheelSpeedStep(it, 1) }, gapMs = 30) { 1f }
        assertEquals(1.1f, got[0], 1e-4f)
        assertEquals(1.2f, got[1], 1e-4f)
        assertEquals(1.3f, got[2], 1e-4f)
    }

    @Test fun wheelStepInTenthsWithinItsEnds() {
        assertEquals(1.1f, wheelSpeedStep(1f, 1), 1e-4f)
        assertEquals(0.9f, wheelSpeedStep(1f, -1), 1e-4f)
        // from a speed between tenths, by its nearest one
        assertEquals(1.4f, wheelSpeedStep(1.33f, 1), 1e-4f)
        assertEquals(1.2f, wheelSpeedStep(1.33f, -1), 1e-4f)
        assertEquals(4f, wheelSpeedStep(4f, 1), 1e-4f)
        assertEquals(0.1f, wheelSpeedStep(0.1f, -1), 1e-4f)
    }

    // --------------------------------------------------- the real SwitchPlayer with a player that reports late

    /** takes a speed but goes on reporting the one before, until [report] */
    private class LatePlayer : VideoPlayer {
        val st = MutableStateFlow(PlayerState(videoId = "a", speed = 1f))
        override val state = st
        val asked = mutableListOf<Float>()
        override fun setSpeed(x: Float) { asked += x }
        /** the player gets to [x] at last */
        fun report(x: Float) { st.value = st.value.copy(speed = x) }
        // a new video reports its start speed only later too
        override fun load(s: Stream, o: PlayOptions) { st.value = st.value.copy(videoId = s.id) }
        override fun play() {}
        override fun pause() {}
        override fun seekTo(ms: Long) {}
        override fun setHeight(h: Int) {}
        override fun setCaptions(c: Caption?, translateTo: String?) {}
        override fun setLoop(on: Boolean) {}
        override fun stop() {}
        @Composable override fun View(modifier: Modifier) {}
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val fake = LatePlayer()
    private val sw = SwitchPlayer(fake, scope)
    private var last: SpeedAsk? = null
    private var clock = 1_000_000L

    /** a press 100 ms after the one before, wired as the app does (Playback.setSpeed sets it through [sw]) */
    private fun press(step: (Float) -> Float): Float {
        clock += 100
        return askSpeed(sw, last, clock, step, sw::setSpeed).also { last = it }.speed
    }

    @After fun end() = scope.cancel()

    @Test fun fourQuickPressesReach2xThroughTheSwitchPlayer() {
        assertEquals(listOf(1.25f, 1.5f, 1.75f, 2f), List(4) { press(up) })
        assertEquals(listOf(1.25f, 1.5f, 1.75f, 2f), fake.asked)
        assertEquals(1f, sw.state.value.speed)
        // the player catches up a step behind (the player's poll): the run goes on from the last one asked for
        fake.report(1.75f)
        assertEquals(2.5f, press(up))
    }

    @Test fun aSpeedSetElsewhereEndsTheRunThroughTheSwitchPlayer() {
        press(up)
        assertEquals(1.5f, press(up))
        // the menu's Normal (or letting go after hold for 2x) sets 1x through the player, which still says 1x
        sw.setSpeed(1f)
        assertEquals(1.25f, press(up))
    }

    @Test fun aNewVideoEndsTheRunThroughTheSwitchPlayer() {
        press(up)
        assertEquals(1.5f, press(up))
        sw.load(Stream("b", "", "", "", 0, 0, "", emptyList(), false, null, emptyList(), emptyList(), emptyList(), 0, ""), PlayOptions())
        assertEquals("b", sw.state.value.videoId)
        // it starts at 1x, as the player still says
        assertEquals(1.25f, press(up))
    }
}
