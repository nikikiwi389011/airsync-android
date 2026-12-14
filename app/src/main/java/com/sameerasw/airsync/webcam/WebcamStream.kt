package com.sameerasw.airsync.webcam

import android.util.Log
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

/**
 * Sends the camera's video to the Mac, which connects to [port].
 *
 * A packet is its length (4 bytes, big endian) and AES-GCM of its kind (1 byte), by how many quarter turns it has to be
 * turned clockwise (1 byte), and HEVC. The nonce counts the packets, so the key must be new for every stream.
 */
internal class WebcamStream(
    private val key: SecretKey,
    private val onNeedsKeyFrame: () -> Unit,
    /** Not called after [close]. Any thread. */
    private val onEnd: () -> Unit,
) {
    private class Packet(val kind: Byte, val turns: Byte, val data: ByteArray)

    private val server = ServerSocket(0)
    val port: Int = server.localPort
    private val packets = LinkedBlockingQueue<Packet>()
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    @Volatile private var config: ByteArray? = null
    /** Too much is waiting, so everything is skipped until a picture that doesn't need the ones before. */
    private var skipping = true

    init {
        thread(name = "webcam-send") { run() }
    }

    private fun run() {
        try {
            server.soTimeout = CONNECT_MS
            val socket = server.accept()
            this.socket = socket
            server.close()
            socket.tcpNoDelay = true
            socket.trafficClass = 0x88
            val output = DataOutputStream(socket.getOutputStream())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            var number = 0L
            onNeedsKeyFrame()
            while (!closed) {
                val packet = packets.take()
                if (packet.kind == END) break
                val nonce = ByteBuffer.allocate(12).putInt(0).putLong(number++).array()
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.update(byteArrayOf(packet.kind, packet.turns))?.let { start ->
                    val end = cipher.doFinal(packet.data)
                    output.writeInt(start.size + end.size)
                    output.write(start)
                    output.write(end)
                } ?: cipher.doFinal(packet.data).let {
                    output.writeInt(it.size)
                    output.write(it)
                }
                output.flush()
            }
        } catch (e: Exception) {
            if (!closed) Log.w("WebcamStream", "The Mac is gone", e)
        }
        runCatching { socket?.close() }
        runCatching { server.close() }
        if (!closed) onEnd()
    }

    fun setConfig(data: ByteArray) {
        config = data
        skipping = true
    }

    /** Always called on the encoder's thread. */
    fun add(data: ByteArray, isKey: Boolean, turns: Int) {
        if (socket == null || closed) return
        if (packets.size > MAX_WAITING && !skipping) {
            packets.clear()
            skipping = true
            onNeedsKeyFrame()
        }
        if (skipping) {
            if (!isKey) return
            skipping = false
            config?.let { packets.add(Packet(CONFIG, turns.toByte(), it)) }
        }
        packets.add(Packet(if (isKey) KEY else OTHER, turns.toByte(), data))
    }

    fun close() {
        closed = true
        packets.clear()
        packets.add(Packet(END, 0, ByteArray(0)))
        runCatching { server.close() }
        runCatching { socket?.close() }
    }

    private companion object {
        const val CONNECT_MS = 15_000
        const val MAX_WAITING = 12
        const val END: Byte = 0
        const val CONFIG: Byte = 1
        const val KEY: Byte = 2
        const val OTHER: Byte = 3
    }
}
