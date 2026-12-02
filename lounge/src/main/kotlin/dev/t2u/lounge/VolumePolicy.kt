package dev.t2u.lounge

/**
 * The volume rule of [Player], written once (PARITY 76). A level a speaker is sent is always within 0..100, because a
 * sender can ask for any Int. With the zero-on-mute policy a muted volume above 0 is sent at level 0.
 */
internal object VolumePolicy {
    /** The level limited to 0..100. */
    fun clamp(level: Int): Int = level.coerceIn(0, 100)

    /** True when the policy is on and [volume] is muted at a level above 0, so its level must drop to 0. */
    fun zeroesOnMute(volume: Volume, zeroOnMute: Boolean): Boolean = zeroOnMute && volume.muted && volume.level > 0

    /** [volume] as the speaker is sent it: the level clamped first, then set to 0 when [zeroesOnMute] holds. */
    fun toSend(volume: Volume, zeroOnMute: Boolean): Volume {
        val clamped = volume.copy(level = clamp(volume.level))
        return if (zeroesOnMute(clamped, zeroOnMute)) clamped.copy(level = 0) else clamped
    }
}
