package io.airstrem.capture

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.airstrem.root.RootAccess
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Privileged system-mix client for AirMusic's official Magisk companion.
 */
class RootAudioCapture(
    private val context: Context,
    private val onPcm: (ShortArray, Int) -> Unit,
    private val onError: (String) -> Unit,
    private val onLog: (String) -> Unit = {},
) {
    private var connection: ServiceConnection? = null
    private var binder: IBinder? = null
    private var readEnd: ParcelFileDescriptor? = null
    private var thread: Thread? = null
    private var prepareThread: Thread? = null
    private var bound = false
    @Volatile private var running = false
    @Volatile private var stopping = false

    fun start(): Boolean {
        stopping = false
        prepareThread = Thread({
            val result = RootAccess.prepareSystemMixService()
            if (stopping) return@Thread
            if (!result.available) {
                onError("Root system-mix preparation failed: ${result.detail}")
            } else if (!bindAirMusicService()) {
                onError("Privileged service was prepared but could not be bound")
            }
        }, "AirStremRootPrepare").also { it.start() }
        return true
    }

    private fun bindAirMusicService(): Boolean {
        val intent = Intent(ACTION_BIND).setComponent(ComponentName(PACKAGE, SERVICE))
        val candidate = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (connection !== this) return
                binder = service
                if (service == null || !beginCapture(service)) {
                    unbindCurrent()
                    onError("The AirMusic privileged service could not start system-mix capture")
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (connection !== this) return
                binder = null
                if (running && !stopping) onError("AirMusic system-mix service disconnected")
            }
        }
        return try {
            connection = candidate
            bound = context.bindService(intent, candidate, Context.BIND_AUTO_CREATE)
            bound
        } catch (_: Throwable) {
            connection = null
            bound = false
            false
        }
    }

    private fun beginCapture(remote: IBinder): Boolean {
        if (!hasPermission(remote)) return false
        return try {
            val pipe = ParcelFileDescriptor.createPipe()
            readEnd = pipe[0]
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(1)
                pipe[1].writeToParcel(data, 0)
                remote.transact(TRANSACTION_START, data, reply, 0)
                reply.readException()
                val ok = reply.readInt() != 0
                pipe[1].close()
                if (!ok) {
                    readEnd?.close()
                    readEnd = null
                    false
                } else {
                    running = true
                    thread = Thread(::readLoop, "AirStremPrivilegedCapture").also { it.start() }
                    true
                }
            } finally {
                data.recycle()
                reply.recycle()
                runCatching { pipe[1].close() }
            }
        } catch (_: Throwable) {
            runCatching { readEnd?.close() }
            readEnd = null
            false
        }
    }

    private fun hasPermission(remote: IBinder): Boolean = try {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        data.writeInterfaceToken(DESCRIPTOR)
        remote.transact(TRANSACTION_PERMISSION, data, reply, 0)
        reply.readException()
        val granted = reply.readInt() != 0
        data.recycle(); reply.recycle()
        granted
    } catch (_: Throwable) {
        false
    }

    private fun readLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pfd = readEnd ?: return
        try {
            FileInputStream(pfd.fileDescriptor).use { input ->
                val bytes = ByteArray(16 * 1024)
                val joined = ByteArray(bytes.size + 3)
                val carry = ByteArray(3)
                var carryCount = 0
                var sampleRate = SAMPLE_RATE
                var candidateRate = sampleRate
                var candidateWindows = 0
                var rateWindowStart = 0L
                var rateWindowFrames = 0L
                while (running) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    if (count == 0) continue
                    System.arraycopy(carry, 0, joined, 0, carryCount)
                    System.arraycopy(bytes, 0, joined, carryCount, count)
                    val total = carryCount + count
                    // Stereo PCM16 must stay aligned to complete 4-byte frames.
                    val usable = total - total % BYTES_PER_FRAME
                    if (usable > 0) {
                        val pcm = ShortArray(usable / 2)
                        ByteBuffer.wrap(joined, 0, usable).order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer().get(pcm)
                        val now = android.os.SystemClock.elapsedRealtimeNanos()
                        if (rateWindowStart == 0L) rateWindowStart = now
                        rateWindowFrames += usable / BYTES_PER_FRAME
                        val elapsed = now - rateWindowStart
                        if (elapsed >= RATE_WINDOW_NANOS) {
                            val measured = rateWindowFrames * 1_000_000_000.0 / elapsed
                            val detected = when {
                                sampleRate == 44_100 && measured >= RATE_TO_48_HZ -> 48_000
                                sampleRate == 48_000 && measured <= RATE_TO_44_HZ -> 44_100
                                else -> sampleRate
                            }
                            if (measured in RATE_MIN_HZ..RATE_MAX_HZ && detected != sampleRate) {
                                if (candidateRate == detected) candidateWindows++ else {
                                    candidateRate = detected
                                    candidateWindows = 1
                                }
                                if (candidateWindows >= RATE_CONFIRM_WINDOWS) {
                                    sampleRate = detected
                                    candidateWindows = 0
                                    onLog("Root PCM rate detected: %.1f Hz -> %d Hz".format(java.util.Locale.US, measured, sampleRate))
                                }
                            } else {
                                candidateRate = sampleRate
                                candidateWindows = 0
                            }
                            rateWindowStart = now
                            rateWindowFrames = 0L
                        }
                        onPcm(pcm, sampleRate)
                    }
                    carryCount = total - usable
                    if (carryCount > 0) System.arraycopy(joined, usable, carry, 0, carryCount)
                }
            }
        } catch (error: Throwable) {
            if (running && !stopping) onError("System-mix PCM pipe stopped: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    fun stop() {
        stopping = true
        running = false
        binder?.let { remote -> runCatching {
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            data.writeInterfaceToken(DESCRIPTOR)
            remote.transact(TRANSACTION_STOP, data, reply, 0)
            reply.readException(); data.recycle(); reply.recycle()
        } }
        runCatching { readEnd?.close() }; readEnd = null
        thread?.interrupt(); thread = null; binder = null
        prepareThread?.interrupt(); prepareThread = null
        unbindCurrent()
    }

    private fun unbindCurrent() {
        val activeConnection = connection
        connection = null
        if (bound && activeConnection != null) runCatching { context.unbindService(activeConnection) }
        bound = false
    }

    companion object {
        private const val PACKAGE = "app.airmusic.amrscservice"
        private const val SERVICE = "app.airmusic.amrscservice.AMRSCService"
        private const val ACTION_BIND = "app.airmusic.amrscservice.BROADCAST_ACTION_BIND_RSC_SERVICE"
        private const val DESCRIPTOR = "app.airmusic.amrscservice.IAMRSCService"
        private const val TRANSACTION_PERMISSION = 2
        private const val TRANSACTION_START = 3
        private const val TRANSACTION_STOP = 4
        private const val SAMPLE_RATE = 44_100
        private const val BYTES_PER_FRAME = 4
        private const val RATE_WINDOW_NANOS = 3_000_000_000L
        private const val RATE_TO_48_HZ = 46_750.0
        private const val RATE_TO_44_HZ = 45_250.0
        private const val RATE_CONFIRM_WINDOWS = 2
        private const val RATE_MIN_HZ = 40_000.0
        private const val RATE_MAX_HZ = 52_000.0
    }
}