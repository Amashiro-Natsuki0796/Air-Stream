package io.airstrem.airplay

/** Simple synchronized short-ring buffer for interleaved stereo PCM. */
class PcmRingBuffer(val capacityFrames: Int) {
    private val buf = ShortArray(capacityFrames * 2)
    private var readPos = 0
    private var writePos = 0
    private var count = 0
    private var overflowFrames = 0L
    private var hasPendingSample = false
    private var pendingSample = 0.toShort()

    @Synchronized
    fun write(samples: ShortArray) {
        if (samples.isEmpty()) return
        var offset = 0
        if (hasPendingSample) {
            appendFrame(pendingSample, samples[0])
            hasPendingSample = false
            offset = 1
        }
        while (offset + 1 < samples.size) {
            appendFrame(samples[offset], samples[offset + 1])
            offset += 2
        }
        if (offset < samples.size) {
            pendingSample = samples[offset]
            hasPendingSample = true
        }
    }

    private fun appendFrame(left: Short, right: Short) {
        buf[writePos] = left
        buf[writePos + 1] = right
        writePos = (writePos + 2) % buf.size
        if (count < capacityFrames) {
            count++
        } else {
            overflowFrames++
            readPos = (readPos + 2) % buf.size
        }
    }

    @Synchronized
    fun read(dst: ShortArray, frames: Int): Int {
        val n = minOf(frames, count)
        for (i in 0 until n) {
            dst[i * 2] = buf[readPos]
            dst[i * 2 + 1] = buf[readPos + 1]
            readPos = (readPos + 2) % buf.size
        }
        count -= n
        return n
    }

    @Synchronized
    fun availableFrames(): Int = count

    @Synchronized
    fun discardOldest(frames: Int): Int {
        val n = minOf(frames.coerceAtLeast(0), count)
        readPos = (readPos + n * 2) % buf.size
        count -= n
        return n
    }

    @Synchronized
    fun clear() {
        readPos = 0
        writePos = 0
        count = 0
        overflowFrames = 0
        hasPendingSample = false
    }

    @Synchronized
    fun drainOverflowFrames(): Long {
        val v = overflowFrames
        overflowFrames = 0
        return v
    }
}
