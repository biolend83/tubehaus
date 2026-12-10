package app.tubehaus.ui

import app.tubehaus.data.Settings
import app.tubehaus.engine.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** a speed picked while watching: for that video, or for its channel; never the Default speed (#367) */
class SpeedPickTest {
    private val ch = "UC" + "a".repeat(22)
    private val other = "UC" + "b".repeat(22)
    private val v = Video("aaaaaaaaaaa", "A", "Channel A", ch, lengthSec = 60)
    private val next = Video("bbbbbbbbbbb", "B", "Channel B", other, lengthSec = 60)

    /** what [Playback.setSpeed] keeps for a pick of [x] while [playing] plays, and where the next video starts */
    private fun pick(set: Settings, open: Video, playing: String?, x: Float): Pair<SpeedPick?, Settings> {
        val p = speedPick(open, playing, x) ?: return null to set
        return p to keepSpeedPick(set, open.channelId, x)
    }

    @Test
    fun perChannelOnKeepsItForTheChannelAndNotTheDefault() {
        val (p, set) = pick(Settings(speed = 1f, speedPerChannel = true), v, v.id, 1.5f)
        assertEquals(1f, set.speed)
        assertEquals(mapOf(ch to 1.5f), set.channelSpeed)
        assertEquals(1.5f, startSpeed(set, ch, v.id, p))
        // another video of the channel starts at its speed, any other channel's at the Default speed
        assertEquals(1.5f, startSpeed(set, ch, "ccccccccccc", p))
        assertEquals(1f, startSpeed(set, other, next.id, p))
    }

    @Test
    fun perChannelOnThePickOfTheDefaultForgetsTheChannel() {
        val start = Settings(speed = 1.25f, speedPerChannel = true, channelSpeed = mapOf(ch to 2f, other to 1.5f))
        val (_, set) = pick(start, v, v.id, 1.25f)
        assertEquals(1.25f, set.speed)
        assertEquals(mapOf(other to 1.5f), set.channelSpeed)
    }

    @Test
    fun perChannelOnWithTheChannelNotKnownYetIsForThisVideoOnly() {
        // opened from a link, an intent, Forward, a cast: only the id is known at first
        val bare = Video(v.id, "", "", "")
        val start = Settings(speed = 1f, speedPerChannel = true)
        val (p, set) = pick(start, bare, bare.id, 2.5f)
        assertEquals(start, set)
        assertEquals(2.5f, startSpeed(set, ch, v.id, p))
        assertEquals(1f, startSpeed(set, other, next.id, p))
    }

    @Test
    fun perChannelOffIsForThisVideoOnly() {
        val start = Settings(speed = 1f, speedPerChannel = false)
        val (p, set) = pick(start, v, v.id, 1.15f)
        assertEquals(start, set)
        // played again (quality, codec, audio only, cast): the pick stays
        assertEquals(1.15f, startSpeed(set, ch, v.id, p))
        // the next video, or another of the same channel: the Default speed
        assertEquals(1f, startSpeed(set, other, next.id, p))
        assertEquals(1f, startSpeed(set, ch, "ccccccccccc", p))
    }

    @Test
    fun perChannelOffLeavesChannelSpeedsSetBeforeAlone() {
        val set = Settings(speed = 1.25f, speedPerChannel = false, channelSpeed = mapOf(ch to 2f))
        assertEquals(1.25f, startSpeed(set, ch, v.id, null))
        assertEquals(mapOf(ch to 2f), keepSpeedPick(set, ch, 3f).channelSpeed)
    }

    @Test
    fun playedAgainKeepsThePickOverTheChannelSpeed() {
        val set = Settings(speed = 1f, speedPerChannel = true, channelSpeed = mapOf(ch to 2f))
        assertEquals(1.75f, startSpeed(set, ch, v.id, SpeedPick(v.id, 1.75f)))
        assertEquals(2f, startSpeed(set, ch, v.id, SpeedPick(next.id, 1.75f)))
    }

    @Test
    fun aPickWhileTheNextVideoLoadsIsNotKeptForIt() {
        // the next video is open, the last one still plays until its stream arrives
        for (perChannel in listOf(true, false)) {
            val start = Settings(speed = 1f, speedPerChannel = perChannel)
            val (p, set) = pick(start, next, v.id, 3f)
            assertNull(p)
            assertEquals(start, set)
            assertEquals(1f, startSpeed(set, other, next.id, p))
        }
        // nothing playing yet at all
        assertNull(speedPick(next, null, 3f))
        assertNull(speedPick(null, v.id, 3f))
    }
}
