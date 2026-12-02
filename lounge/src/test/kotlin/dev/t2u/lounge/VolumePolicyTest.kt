package dev.t2u.lounge

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The volume rule: a level is always within 0..100, and a muted speaker drops to level 0 when the policy asks. */
class VolumePolicyTest {
    @Test
    fun clampKeepsTheLevelWithinZeroAndOneHundred() {
        assertEquals(0, VolumePolicy.clamp(-5))
        assertEquals(100, VolumePolicy.clamp(150))
        assertEquals(50, VolumePolicy.clamp(50))
    }

    @Test
    fun toSendZeroesAMutedVolumeWhenTheLevelShouldDropOnMute() {
        assertEquals(Volume(0, true), VolumePolicy.toSend(Volume(30, muted = true), zeroOnMute = true))
    }

    @Test
    fun toSendKeepsTheLevelOfAMutedVolumeWithoutThePolicy() {
        assertEquals(Volume(30, true), VolumePolicy.toSend(Volume(30, muted = true), zeroOnMute = false))
    }

    @Test
    fun toSendNeverZeroesAnUnmutedVolume() {
        assertEquals(Volume(30, false), VolumePolicy.toSend(Volume(30, muted = false), zeroOnMute = true))
    }

    @Test
    fun toSendKeepsAMutedVolumeThatIsAlreadyAtZero() {
        assertEquals(Volume(0, true), VolumePolicy.toSend(Volume(0, muted = true), zeroOnMute = true))
    }

    @Test
    fun toSendClampsBeforeTheZeroRule() {
        assertEquals(Volume(100, true), VolumePolicy.toSend(Volume(150, muted = true), zeroOnMute = false))
        assertEquals(Volume(0, true), VolumePolicy.toSend(Volume(150, muted = true), zeroOnMute = true))
        assertEquals(Volume(0, false), VolumePolicy.toSend(Volume(-3, muted = false), zeroOnMute = true))
    }

    @Test
    fun zeroesOnMuteNeedsThePolicyMuteAndALevelAboveZero() {
        assertTrue(VolumePolicy.zeroesOnMute(Volume(30, true), zeroOnMute = true))
        assertFalse(VolumePolicy.zeroesOnMute(Volume(30, true), zeroOnMute = false))
        assertFalse(VolumePolicy.zeroesOnMute(Volume(30, false), zeroOnMute = true))
        assertFalse(VolumePolicy.zeroesOnMute(Volume(0, true), zeroOnMute = true))
    }
}
