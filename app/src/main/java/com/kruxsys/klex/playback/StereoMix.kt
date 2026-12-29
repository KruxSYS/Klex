package com.kruxsys.klex.playback

/**
 * Where each channel of decoded audio belongs, and how loud it goes into the left and right of a stereo mix (ITU-style;
 * the bass channel is left out). Pure.
 *
 * ✅ By position, not by number: channels come in the order of their bits in Android's channel mask. Going by the number
 * alone sent the back centre of 6.1 to the right, and took a back speaker of 4.0 for the centre.
 */
class StereoMix private constructor(val left: FloatArray, val right: FloatArray, /** The centre channel, or -1. */ val centre: Int) {

    companion object {
        // android.media.AudioFormat.CHANNEL_OUT_*
        private const val FRONT_LEFT = 0x4
        private const val FRONT_RIGHT = 0x8
        private const val FRONT_CENTRE = 0x10
        private const val BASS = 0x20
        private const val BACK_LEFT = 0x40
        private const val BACK_RIGHT = 0x80
        private const val BACK_CENTRE = 0x400
        private const val SIDE_LEFT = 0x800
        private const val SIDE_RIGHT = 0x1000

        private const val QUAD = FRONT_LEFT or FRONT_RIGHT or BACK_LEFT or BACK_RIGHT
        private const val SURROUND_5_1 = QUAD or FRONT_CENTRE or BASS

        /** What Android takes [channels] channels for when the decoder doesn't say. */
        private fun usualMask(channels: Int): Int = when (channels) {
            3 -> FRONT_LEFT or FRONT_RIGHT or FRONT_CENTRE
            4 -> QUAD
            5 -> QUAD or FRONT_CENTRE
            6 -> SURROUND_5_1
            7 -> SURROUND_5_1 or BACK_CENTRE
            else -> SURROUND_5_1 or SIDE_LEFT or SIDE_RIGHT
        }

        /** [mask]: Android's channel mask from the decoder; ignored when it doesn't fit [channels]. */
        fun of(channels: Int, mask: Int?): StereoMix {
            val positions = mask?.takeIf { Integer.bitCount(it) == channels } ?: usualMask(channels)
            val left = FloatArray(channels)
            val right = FloatArray(channels)
            var centre = -1
            var rest = positions
            for (i in 0 until channels) {
                val bit = Integer.lowestOneBit(rest)
                rest = rest and bit.inv()
                val (l, r) = when (bit) {
                    FRONT_LEFT -> 1f to 0f
                    FRONT_RIGHT -> 0f to 1f
                    FRONT_CENTRE -> K to K
                    BACK_LEFT, SIDE_LEFT -> K to 0f
                    BACK_RIGHT, SIDE_RIGHT -> 0f to K
                    BACK_CENTRE -> 0.5f to 0.5f
                    BASS, 0 -> 0f to 0f
                    // Height and wide speakers: both sides, quietly. No film a phone or TV decodes has them.
                    else -> 0.35f to 0.35f
                }
                if (bit == FRONT_CENTRE) centre = i
                left[i] = l
                right[i] = r
            }
            return StereoMix(left, right, centre)
        }

        private const val K = 0.7071f
    }
}
