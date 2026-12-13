package com.sameerasw.airsync.mac

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.max
import kotlin.math.min

/**
 * Plays the Mac's sound alongside the phone's own, by never asking for audio focus.
 *
 * The Mac sends 48 kHz stereo in encrypted packets of 5 ms over UDP. A packet is its number (8 bytes, big
 * endian), then AES-GCM of a flag byte and the samples, with the number as the nonce. Flag 1 marks the last
 * packet before silence, when the Mac sends nothing. Every packet comes twice, in case one is lost.
 */
internal class MacAudioPlayer(context: Context, private val key: SecretKey) {
    private val socket = DatagramSocket().apply { receiveBufferSize = 1 shl 18 }
    val port: Int get() = socket.localPort

    @Volatile
    private var running = true

    /** Silent, but still keeping up, so it can carry on at once. */
    @Volatile
    var muted = false

    private val packets = PacketBuffer()
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirSync:MacAudio")
        .apply { setReferenceCounted(false) }

    /** Otherwise Wi-Fi naps between packets and hands them over in bunches. */
    private val wifiLock = context.getSystemService(WifiManager::class.java)
        .createWifiLock(
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "AirSync:MacAudio"
        )
        .apply { setReferenceCounted(false) }

    private val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
        )
        .setBufferSizeInBytes(
            max(
                AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                ),
                FRAMES * 4 * 4
            )
        )
        // Like music apps. The low latency mixer runs every 4 ms, and Bluetooth pops whenever the phone is late for it.
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
        .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
        .build()

    private val receiver = Thread(::receive, "MacAudioReceive")
    private val player = Thread(::play, "MacAudioPlay")

    fun start() {
        Log.d(TAG, "Track buffer: ${track.bufferSizeInFrames * 1000 / SAMPLE_RATE} ms")
        receiver.start()
        player.start()
    }

    fun stop() {
        if (!running) return
        running = false
        socket.close()
        packets.wake()
        // Quiet at once, instead of after what's already queued. The player thread releases it.
        runCatching {
            track.pause()
            track.flush()
        }
    }

    private fun receive() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val packet = DatagramPacket(ByteArray(2048), 2048)
        while (running) {
            try {
                packet.length = packet.data.size
                socket.receive(packet)
                if (packet.length < 8 + 16 + 1) continue
                val nonce = ByteArray(12)
                System.arraycopy(packet.data, 0, nonce, 4, 8)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                val plain = cipher.doFinal(packet.data, 8, packet.length - 8)
                if (plain.size != 1 + FRAMES * 4) continue
                val samples = ShortArray(FRAMES * 2)
                ByteBuffer.wrap(plain, 1, FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                packets.add(ByteBuffer.wrap(nonce, 4, 8).long, samples, isLast = plain[0].toInt() == 1)
            } catch (_: GeneralSecurityException) {
                // Not from the Mac, or damaged
            } catch (e: SocketException) {
                if (running) Log.w(TAG, "Receiving failed", e)
                return
            }
        }
    }

    private fun play() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val output = ShortArray(FRAMES * 2)
        // In frames. Like the playback position, it wraps around.
        var written = 0
        fun write(samples: ShortArray, mode: Int): Boolean {
            val count = track.write(samples, 0, samples.size, mode)
            written += max(count, 0) / 2
            return count >= 0
        }
        // Sound the track still has, less what it needs to keep going.
        val resampler = Resampler(packets) { (written - track.playbackHeadPosition) * 1000L / SAMPLE_RATE - TRACK_MARGIN_MS }
        var dropouts = 0
        try {
            while (running) {
                if (!packets.waitForStart(IDLE_MS)) {
                    // Nothing for a while: let the phone rest until the Mac plays something.
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                    release()
                    if (running) packets.waitForStart(0)
                }
                if (!running) break
                if (packets.droppedOut) {
                    dropouts++
                    Log.d(TAG, "Dropout $dropouts, now buffering ${packets.targetMs} ms, ${packets.report()}")
                }
                wakeLock.acquire(WAKE_LOCK_MS)
                wifiLock.acquire()
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                // Otherwise the track takes the first packets all at once, which leaves none in reserve.
                val silence = ShortArray(track.bufferSizeInFrames * 2)
                write(silence, AudioTrack.WRITE_NON_BLOCKING)
                resampler.restart()
                var more = true
                while (running && more) {
                    more = resampler.read(output)
                    if (muted) output.fill(0)
                    if (!write(output, AudioTrack.WRITE_BLOCKING)) return
                }
            }
        } catch (e: IllegalStateException) {
            if (running) Log.w(TAG, "Playing failed", e)
        } finally {
            track.release()
            release()
        }
    }

    private fun release() {
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
    }

    /**
     * Puts packets in order and holds enough of them to ride out uneven Wi-Fi: little at first, more after a
     * dropout, then less again.
     */
    internal class PacketBuffer {
        private val slots = arrayOfNulls<ShortArray>(SLOTS)
        private val numbers = LongArray(SLOTS) { -1 }
        private var next = 0L
        private var newest = -1L
        private var lastBeforeSilence = -1L
        private var target = START_PACKETS
        private var steady = 0
        private var ranOutAt = 0L
        private var awake = false
        private var lost = 0
        private var late = 0

        @get:Synchronized
        var droppedOut = false
            private set

        @get:Synchronized
        val targetMs: Int get() = target * PACKET_MS

        @Synchronized
        fun report() = "$lost lost and $late late packets so far"

        /** Packets waiting, compared to how many there should be. */
        @get:Synchronized
        val excess: Int get() = (newest - next + 1).toInt() - target

        @Synchronized
        fun add(number: Long, samples: ShortArray, isLast: Boolean) {
            if (number < next) return
            // The player fell far behind, so what's waiting is no longer worth playing.
            if (number - next >= SLOTS) next = number
            val slot = (number % SLOTS).toInt()
            slots[slot] = samples
            numbers[slot] = number
            if (number > newest) newest = number
            if (isLast) lastBeforeSilence = number
            (this as Object).notifyAll()
        }

        /** Returns false if nothing arrived in [timeoutMs]. 0 waits for as long as it takes. */
        @Synchronized
        fun waitForStart(timeoutMs: Long): Boolean {
            val end = System.currentTimeMillis() + timeoutMs
            while (!awake) {
                val waiting = newest - next + 1
                if (waiting > 0 && ranOutAt > 0) {
                    // The Mac also stops sending when its apps stop playing. Only a short gap is a dropout.
                    droppedOut = System.currentTimeMillis() - ranOutAt < PAUSE_MS
                    if (droppedOut) target = min(target * 3 / 2, MAX_PACKETS)
                    ranOutAt = 0
                }
                if (waiting >= target || waiting > 0 && lastBeforeSilence == newest) {
                    // After a gap, start from the newest packets rather than adding delay.
                    if (waiting > target) next = newest - target + 1
                    steady = 0
                    return true
                }
                val left = if (timeoutMs == 0L) 0 else end - System.currentTimeMillis()
                if (timeoutMs != 0L && left <= 0) return false
                (this as Object).wait(left)
            }
            return false
        }

        /**
         * The next packet, [LOST] if it never came, or null if there are no more for now. If it's only late, this waits
         * for it as long as the track can go without: [spareMs].
         */
        @Synchronized
        fun take(spareMs: () -> Long): ShortArray? {
            if (next > newest && lastBeforeSilence != newest) {
                val spare = spareMs()
                val start = SystemClock.elapsedRealtime()
                while (next > newest && !awake) {
                    val left = start + spare - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    (this as Object).wait(left)
                }
                // That was close, so hold more from now on.
                if (next <= newest && SystemClock.elapsedRealtime() - start > spare / 2) {
                    late++
                    steady = 0
                    target = min(target + 2, MAX_PACKETS)
                }
            }
            if (next > newest) {
                ranOutAt = if (lastBeforeSilence == newest) 0 else System.currentTimeMillis()
                droppedOut = false
                return null
            }
            val slot = (next % SLOTS).toInt()
            val samples = if (numbers[slot] == next) slots[slot] else null
            slots[slot] = null
            next++
            if (++steady >= STEADY_PACKETS && target > MIN_PACKETS) {
                steady = 0
                target--
            }
            if (samples == null) lost++
            return samples ?: LOST
        }

        /** Lets the player thread finish. */
        @Synchronized
        fun wake() {
            awake = true
            (this as Object).notifyAll()
        }
    }

    /**
     * The Mac's clock and the earbuds' never run at quite the same speed. This plays up to 0.5% faster or slower
     * to keep the delay steady, which is too little to hear.
     */
    private class Resampler(private val packets: PacketBuffer, private val spareMs: () -> Long) {
        // The four frames around the current position, left and right.
        private val window = FloatArray(8)
        private var position = 0.0
        private var speed = 1.0
        private var averageExcess = 0.0
        private var packet: ShortArray? = null
        private var index = 0
        private var fadeIn = 0

        /** The last sound before a gap, fading out while what comes after it fades in. */
        private val tail = FloatArray(2)
        private var blend = 0

        fun restart() {
            window.fill(0f)
            position = 0.0
            averageExcess = 0.0
            speed = 1.0
            packet = null
            index = 0
            fadeIn = FRAMES
            blend = 0
        }

        /** Fills [output], and returns false when the sound has run out. */
        fun read(output: ShortArray): Boolean {
            averageExcess += (packets.excess - averageExcess) * 0.005
            speed = 1.0 + (averageExcess * 0.0005).coerceIn(-0.005, 0.005)
            for (frame in 0 until FRAMES) {
                while (position >= 1) {
                    if (!advance()) {
                        fadeOut(output, frame)
                        return false
                    }
                    position -= 1
                }
                val t = position.toFloat()
                val gain = if (fadeIn > 0) 1f - fadeIn-- / FRAMES.toFloat() else 1f
                for (side in 0..1) {
                    val a = window[side]
                    val b = window[2 + side]
                    val c = window[4 + side]
                    val d = window[6 + side]
                    // Catmull-Rom curve between b and c
                    val value = b + 0.5f * t * (c - a + t * (2 * a - 5 * b + 4 * c - d + t * (3 * (b - c) + d - a)))
                    output[frame * 2 + side] = (value * gain).coerceIn(-32768f, 32767f).toInt().toShort()
                }
                position += speed
            }
            return true
        }

        /** Instead of a click. */
        private fun fadeOut(output: ShortArray, start: Int) {
            for (frame in start until FRAMES) {
                for (side in 0..1) {
                    window[6 + side] *= 0.98f
                    output[frame * 2 + side] = window[6 + side].toInt().toShort()
                }
            }
        }

        private fun advance(): Boolean {
            if (packet == null || index >= FRAMES) {
                packet = packets.take(spareMs) ?: return false
                index = 0
            }
            System.arraycopy(window, 2, window, 0, 6)
            val samples = packet!!
            if (samples === LOST) {
                // Fade the last sound out instead of clicking.
                for (side in 0..1) {
                    window[6 + side] *= 0.98f
                    tail[side] = window[6 + side]
                }
                blend = BLEND_FRAMES
            } else {
                val new = 1f - blend / BLEND_FRAMES.toFloat()
                for (side in 0..1) window[6 + side] = samples[index * 2 + side] * new + tail[side] * (1f - new)
                if (blend > 0) blend--
            }
            index++
            return true
        }
    }

    private companion object {
        const val TAG = "MacAudioPlayer"
        const val SAMPLE_RATE = 48_000

        /** In a packet */
        const val FRAMES = 240
        const val PACKET_MS = 5
        const val SLOTS = 256

        const val MIN_PACKETS = 12
        const val START_PACKETS = 16
        const val MAX_PACKETS = 60

        /** 2 ms */
        const val BLEND_FRAMES = 96

        /** Buffer one packet less after a minute without trouble. Any sooner, and it would soon be too few again. */
        const val STEADY_PACKETS = 12_000

        /** Kept in the track, as waking up to write takes a moment. */
        const val TRACK_MARGIN_MS = 20L

        const val PAUSE_MS = 400L
        const val IDLE_MS = 2_000L
        const val WAKE_LOCK_MS = 4 * 60 * 60 * 1000L

        val LOST = ShortArray(0)
    }
}
