package io.github.bilidownload

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Offline decoder for KGM, KGMA and VPR encryption version 3 with key slot 1. */
internal object KgmDecoder {
    const val DAMAGED = "酷狗 KGM/VPR 文件已损坏或音频格式无法识别。"
    const val DATABASE_KEY = "酷狗 KGM/VPR v5 需要客户端数据库中的密钥，暂不支持离线解锁。"

    private const val HEADER_SIZE = 0x3C
    private val KGM_MAGIC = byteArrayOf(
        0x7C, 0xD5.toByte(), 0x32, 0xEB.toByte(), 0x86.toByte(), 0x02, 0x7F, 0x4B,
        0xA8.toByte(), 0xAF.toByte(), 0xA6.toByte(), 0x8E.toByte(), 0x0F, 0xFF.toByte(), 0x99.toByte(), 0x14
    )
    private val VPR_MAGIC = byteArrayOf(
        0x05, 0x28, 0xBC.toByte(), 0x96.toByte(), 0xE9.toByte(), 0xE4.toByte(), 0x5A, 0x43,
        0x91.toByte(), 0xAA.toByte(), 0xBD.toByte(), 0xD0.toByte(), 0x7A, 0xF5.toByte(), 0x36, 0x31
    )
    private val SLOT_KEY = byteArrayOf(0x6C, 0x2C, 0x2F, 0x27)
    private val VPR_MASK_DIFF = byteArrayOf(
        0x25, 0xDF.toByte(), 0xE8.toByte(), 0xA6.toByte(), 0x75, 0x1E, 0x75, 0x0E,
        0x2F, 0x80.toByte(), 0xF3.toByte(), 0x2D, 0xB8.toByte(), 0xB6.toByte(), 0xE3.toByte(), 0x11,
        0x00
    )

    fun isKgm(head: ByteArray): Boolean = startsWith(head, KGM_MAGIC) || startsWith(head, VPR_MAGIC)

    fun payload(head: ByteArray, size: Long): AudioPayload {
        if (head.size < HEADER_SIZE || !isKgm(head)) throw BiliException(DAMAGED)

        val header = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val version = header.getInt(0x14).toUInt()
        if (version != 3u) {
            val message = if (version == 5u) DATABASE_KEY else "暂不支持酷狗 KGM/VPR 加密版本 $version。"
            throw BiliException(message)
        }

        val slot = header.getInt(0x18).toUInt()
        if (slot != 1u) throw BiliException("暂不支持酷狗 KGM/VPR 密钥槽 $slot。")

        val audioStart = header.getInt(0x10).toUInt().toLong()
        if (audioStart < HEADER_SIZE || audioStart >= size) throw BiliException(DAMAGED)

        // Unlock Music CLI's v3 cipher uses a reordered MD5 digest for each of its two tables.
        val isVpr = startsWith(head, VPR_MAGIC)
        val slotMask = kugouDigest(SLOT_KEY)
        val fileMask = kugouDigest(head.copyOfRange(0x2C, HEADER_SIZE)) + 0x6B.toByte()
        return AudioPayload(audioStart, size - audioStart, unknownHeaderMessage = DAMAGED) { buffer, count, offset ->
            for (index in 0 until count) {
                val position = offset + index
                val fileByte = fileMask[(position % fileMask.size).toInt()].toInt()
                val slotByte = slotMask[(position % slotMask.size).toInt()].toInt()
                val value = buffer[index].toInt() xor fileByte
                val positionMask = position xor (position ushr 8) xor (position ushr 16) xor (position ushr 24)
                var plain = value xor (value shl 4) xor slotByte xor positionMask.toInt()
                if (isVpr) plain = plain xor VPR_MASK_DIFF[(position % VPR_MASK_DIFF.size).toInt()].toInt()
                buffer[index] = plain.toByte()
            }
        }
    }

    private fun kugouDigest(key: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("MD5").digest(key)
        val mask = ByteArray(digest.size)
        for (offset in mask.indices step 2) digest.copyInto(mask, offset, 14 - offset, 16 - offset)
        return mask
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) if (bytes[index] != prefix[index]) return false
        return true
    }
}
