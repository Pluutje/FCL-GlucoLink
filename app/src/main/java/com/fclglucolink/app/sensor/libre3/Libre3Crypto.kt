package com.fclglucolink.app.sensor.libre3

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * RONDE 263 — decrypts and encrypts the data packets of a Libre 3 sensor.
 *
 * It is plain AES-128 in CCM mode (RFC 3610) with a 13 byte nonce, a 4 byte tag and no extra data.
 * It follows `bcrypt.cpp` of JugglucoNG. No native library is needed for this part.
 *
 * The key ([kEnc], 16 bytes) and [ivEnc] (8 bytes) come from the security handshake with the sensor.
 *
 * Packet on the air: ciphertext + 4 bytes tag + 2 bytes sequence number (little endian).
 * Nonce (13 bytes): sequence (2) + packet kind descriptor (3) + [ivEnc] (8).
 *
 * Not thread safe for [encrypt] (it counts the outgoing sequence). Use one instance per connection.
 */
class Libre3Crypto(kEnc: ByteArray, private val ivEnc: ByteArray) {

    init {
        require(kEnc.size == 16) { "kEnc must be 16 bytes" }
        require(ivEnc.size == IV_LEN) { "ivEnc must be 8 bytes" }
    }

    private val key = SecretKeySpec(kEnc, "AES")
    private var outSequence = 1

    /** Decrypts one packet. Returns null if the tag does not match or the packet is too short. */
    fun decrypt(kind: Kind, packet: ByteArray): ByteArray? {
        if (packet.size < MIN_PACKET) return null
        val cipherLen = packet.size - SEQ_LEN
        val nonce = ByteArray(NONCE_LEN)
        nonce[0] = packet[cipherLen]
        nonce[1] = packet[cipherLen + 1]
        kind.descriptor.copyInto(nonce, 2)
        ivEnc.copyInto(nonce, 5)
        return ccmDecrypt(packet.copyOfRange(0, cipherLen), nonce)
    }

    /** Encrypts one command. The result is ciphertext + tag + 2 bytes sequence. */
    fun encrypt(kind: Kind, plain: ByteArray): ByteArray {
        val seq = outSequence
        val nonce = ByteArray(NONCE_LEN)
        nonce[0] = (seq and 0xFF).toByte()
        nonce[1] = ((seq shr 8) and 0xFF).toByte()
        kind.descriptor.copyInto(nonce, 2)
        ivEnc.copyInto(nonce, 5)
        val body = ccmEncrypt(plain, nonce)
        outSequence++
        return body + byteArrayOf(nonce[0], nonce[1])
    }

    /** The packet kinds. The descriptor is part of the nonce. */
    enum class Kind(val descriptor: ByteArray) {
        /** Commands to the sensor (history/clinical/event log requests) — kind 0. */
        COMMAND_OUT(byteArrayOf(0x00, 0x00, 0x00)),
        /** Patch control characteristic — kind 1 (JugglucoNG `access1100`, content not used). */
        PATCH_CONTROL(byteArrayOf(0x00, 0x00, 0x0F)),
        /** Patch status — kind 2. */
        PATCH_STATUS(byteArrayOf(0x00, 0x00, 0xF0.toByte())),
        /** One-minute glucose packet — kind 3. */
        ONE_MINUTE(byteArrayOf(0x00, 0x0F, 0x00)),
        /** Historic packet — kind 4. */
        HISTORIC(byteArrayOf(0x00, 0xF0.toByte(), 0x00)),
        /** Clinical (fast) data — kind 5. */
        FAST_DATA(byteArrayOf(0x0F, 0x00, 0x00)),
        /** Event log — kind 6. */
        EVENT_LOG(byteArrayOf(0xF0.toByte(), 0x00, 0x00)),
        /** Factory data — kind 7 (not used by JugglucoNG). */
        FACTORY_DATA(byteArrayOf(0x44, 0x00, 0x00))
    }

    // ---- AES-CCM (RFC 3610), L = 2, M = 4, no additional data ----

    private fun aesBlock(block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(block)
    }

    private fun ctrBlock(nonce: ByteArray, counter: Int): ByteArray {
        val a = ByteArray(16)
        a[0] = 0x01 // L' = L - 1 = 1
        nonce.copyInto(a, 1)
        a[14] = ((counter shr 8) and 0xFF).toByte()
        a[15] = (counter and 0xFF).toByte()
        return a
    }

    private fun macOf(message: ByteArray, nonce: ByteArray): ByteArray {
        val b0 = ByteArray(16)
        b0[0] = 0x09 // no AAD, M' = (4-2)/2 = 1 -> 1 shl 3, L' = 1
        nonce.copyInto(b0, 1)
        b0[14] = ((message.size shr 8) and 0xFF).toByte()
        b0[15] = (message.size and 0xFF).toByte()
        var x = aesBlock(b0)
        var pos = 0
        while (pos < message.size) {
            val block = ByteArray(16)
            val n = minOf(16, message.size - pos)
            message.copyInto(block, 0, pos, pos + n)
            for (i in 0 until 16) block[i] = (block[i].toInt() xor x[i].toInt()).toByte()
            x = aesBlock(block)
            pos += 16
        }
        return x
    }

    private fun xorCtr(data: ByteArray, nonce: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var pos = 0
        var counter = 1
        while (pos < data.size) {
            val s = aesBlock(ctrBlock(nonce, counter))
            val n = minOf(16, data.size - pos)
            for (i in 0 until n) out[pos + i] = (data[pos + i].toInt() xor s[i].toInt()).toByte()
            pos += 16
            counter++
        }
        return out
    }

    private fun ccmEncrypt(plain: ByteArray, nonce: ByteArray): ByteArray {
        val mac = macOf(plain, nonce)
        val s0 = aesBlock(ctrBlock(nonce, 0))
        val tag = ByteArray(TAG_LEN) { (mac[it].toInt() xor s0[it].toInt()).toByte() }
        return xorCtr(plain, nonce) + tag
    }

    private fun ccmDecrypt(cipherAndTag: ByteArray, nonce: ByteArray): ByteArray? {
        if (cipherAndTag.size < TAG_LEN) return null
        val cipherLen = cipherAndTag.size - TAG_LEN
        val plain = xorCtr(cipherAndTag.copyOfRange(0, cipherLen), nonce)
        val mac = macOf(plain, nonce)
        val s0 = aesBlock(ctrBlock(nonce, 0))
        var diff = 0
        for (i in 0 until TAG_LEN) {
            val expected = mac[i].toInt() xor s0[i].toInt()
            diff = diff or (expected xor cipherAndTag[cipherLen + i].toInt())
        }
        return if ((diff and 0xFF) == 0) plain else null
    }

    companion object {
        private const val IV_LEN = 8
        private const val NONCE_LEN = 13
        private const val TAG_LEN = 4
        private const val SEQ_LEN = 2
        /** At least one plain byte + tag + sequence (JugglucoNG demands more than 6 bytes). */
        private const val MIN_PACKET = TAG_LEN + SEQ_LEN + 1
    }
}
