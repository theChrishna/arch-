package com.instanthotspot.ble

import java.io.ByteArrayOutputStream

/**
 * Tiny 3-byte chunking layer so messages larger than 20 bytes work reliably
 * regardless of negotiated BLE ATT MTU:
 * [msgId(1) | chunkIndex(1) | totalChunks(1) | payload...]
 */
object BleFraming {
    private const val HEADER_LEN = 3

    fun split(msgId: Int, payload: ByteArray, maxFrameSize: Int): List<ByteArray> {
        val chunkPayloadSize = (maxFrameSize - HEADER_LEN).coerceAtLeast(17)
        val total = ((payload.size + chunkPayloadSize - 1) / chunkPayloadSize).coerceAtLeast(1)
        require(total <= 255) { "Message too large to frame" }
        val frames = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * chunkPayloadSize
            val end = minOf(start + chunkPayloadSize, payload.size)
            val len = end - start
            val frame = ByteArray(HEADER_LEN + len)
            frame[0] = (msgId and 0xFF).toByte()
            frame[1] = (i and 0xFF).toByte()
            frame[2] = (total and 0xFF).toByte()
            System.arraycopy(payload, start, frame, HEADER_LEN, len)
            frames.add(frame)
        }
        return frames
    }

    class Reassembler {
        private var currentMsgId: Int = -1
        private var totalChunks: Int = 0
        private var receivedChunks = mutableMapOf<Int, ByteArray>()

        fun accept(frame: ByteArray): ByteArray? {
            if (frame.size < HEADER_LEN) return null
            val msgId = frame[0].toInt() and 0xFF
            val index = frame[1].toInt() and 0xFF
            val total = frame[2].toInt() and 0xFF
            if (total == 0 || index >= total) return null

            if (msgId != currentMsgId || total != totalChunks) {
                currentMsgId = msgId
                totalChunks = total
                receivedChunks.clear()
            }
            receivedChunks[index] = frame.copyOfRange(HEADER_LEN, frame.size)
            if (receivedChunks.size < totalChunks) return null

            val out = ByteArrayOutputStream()
            for (i in 0 until totalChunks) {
                val part = receivedChunks[i] ?: return null
                out.write(part)
            }
            currentMsgId = -1
            totalChunks = 0
            receivedChunks.clear()
            return out.toByteArray()
        }

        fun reset() {
            currentMsgId = -1
            totalChunks = 0
            receivedChunks.clear()
        }
    }
}
