package sim

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Stateless Philox4x32-10 counter-based PRNG (Salmon et al., SC11).
 *
 * Maps (masterSeed, outerIdx, innerIdx, nightSlotIdx, stepIdx, channelId) -> uniform (0, 1)
 * without mutable state, guaranteeing common random numbers across policies even when one
 * policy triggers variable rescue/bolus events on an intermediate step.
 */
object Philox32 {
    private const val PHILOX_M0 = 0xD2511F53u
    private const val PHILOX_M1 = 0xCD9E8D57u
    private const val PHILOX_W0 = 0x9E3779B9u
    private const val PHILOX_W1 = 0xBB67AE85u

    fun rawU32(
        masterSeed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlotIdx: Int,
        stepIdx: Int,
        channelId: Int
    ): UInt {
        // Pack 4x32-bit counter and 2x32-bit key (mixing nightSlotIdx into key via golden ratio)
        var c0 = outerIdx.toUInt()
        var c1 = innerIdx.toUInt()
        var c2 = stepIdx.toUInt()
        var c3 = (channelId.toUInt() xor (nightSlotIdx.toUInt() * 0x85EBCA6Bu))

        var k0 = (masterSeed.toULong() and 0xFFFFFFFFuL).toUInt() xor (nightSlotIdx.toUInt() * 0xC2B2AE35u)
        var k1 = ((masterSeed.toULong() shr 32) and 0xFFFFFFFFuL).toUInt() xor 0x27D4EB2Fu

        repeat(10) {
            val p0 = PHILOX_M0.toULong() * c0.toULong()
            val p1 = PHILOX_M1.toULong() * c2.toULong()
            val hi0 = (p0 shr 32).toUInt()
            val lo0 = (p0 and 0xFFFFFFFFuL).toUInt()
            val hi1 = (p1 shr 32).toUInt()
            val lo1 = (p1 and 0xFFFFFFFFuL).toUInt()

            val next0 = hi1 xor c1 xor k0
            val next1 = lo1
            val next2 = hi0 xor c3 xor k1
            val next3 = lo0

            c0 = next0
            c1 = next1
            c2 = next2
            c3 = next3

            k0 += PHILOX_W0
            k1 += PHILOX_W1
        }
        return c0
    }

    /** Open interval (0, 1) using (u + 0.5) / 2^32 so Box-Muller ln(u) never hits ln(0). */
    fun uniform01(
        masterSeed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlotIdx: Int,
        stepIdx: Int,
        channelId: Int
    ): Double {
        val u = rawU32(masterSeed, outerIdx, innerIdx, nightSlotIdx, stepIdx, channelId)
        return (u.toDouble() + 0.5) / 4294967296.0
    }

    /** Standard normal N(0, 1) draw consuming (channelId, channelId + 1000). */
    fun standardNormal(
        masterSeed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlotIdx: Int,
        stepIdx: Int,
        channelId: Int
    ): Double {
        val u1 = uniform01(masterSeed, outerIdx, innerIdx, nightSlotIdx, stepIdx, channelId)
        val u2 = uniform01(masterSeed, outerIdx, innerIdx, nightSlotIdx, stepIdx, channelId + 1000)
        return sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
    }
}
