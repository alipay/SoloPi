package com.alipay.pi.testing

import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** Read-only compatibility for parameters exported by legacy SoloPi. */
internal object LegacySoloPiCrypto {
    const val DEFAULT_SEED = ""

    fun decrypt(value: String, seed: String = DEFAULT_SEED): String {
        require(seed.isNotEmpty()) { "A legacy AES seed is required" }
        require(value.length % 2 == 0 && value.matches(Regex("^[0-9A-Fa-f]+$"))) {
            "legacy encrypted value is not hexadecimal"
        }
        val encrypted = ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        val key = deriveKey(seed)
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(encrypted).toString(StandardCharsets.UTF_8)
    }

    internal fun deriveKey(seed: String): ByteArray =
        LegacySha1Prng.derive(seed.toByteArray(StandardCharsets.US_ASCII), 32)
}

/**
 * Kotlin port of Android's removed SHA1PRNG derivator. It exists only so old encrypted exports
 * remain readable; it must not be used for new encryption or key generation.
 */
private class LegacySha1Prng {
    private val seed = IntArray(HASH_OFFSET + EXTRAFRAME_OFFSET).apply {
        this[HASH_OFFSET] = H0
        this[HASH_OFFSET + 1] = H1
        this[HASH_OFFSET + 2] = H2
        this[HASH_OFFSET + 3] = H3
        this[HASH_OFFSET + 4] = H4
    }
    private var seedLength = 0L
    private val copies = IntArray(2 * FRAME_LENGTH + EXTRAFRAME_OFFSET)
    private val nextBytes = ByteArray(DIGEST_LENGTH)
    private var nextByteIndex = HASH_BYTES_TO_USE
    private var counter = COUNTER_BASE
    private var state = UNDEFINED

    private fun setSeed(value: ByteArray) {
        if (state == NEXT_BYTES) {
            System.arraycopy(copies, HASH_COPY_OFFSET, seed, HASH_OFFSET, EXTRAFRAME_OFFSET)
        }
        state = SET_SEED
        if (value.isNotEmpty()) {
            updateHash(seed, value, 0, value.lastIndex)
            seedLength += value.size
        }
    }

    @Synchronized
    private fun nextBytes(output: ByteArray) {
        val extraBytes = 7
        val lastWord = if (seed[BYTES_OFFSET] == 0) {
            0
        } else {
            (seed[BYTES_OFFSET] + extraBytes) shr (3 - 1)
        }
        when (state) {
            UNDEFINED -> error("No seed supplied")
            SET_SEED -> {
                System.arraycopy(seed, HASH_OFFSET, copies, HASH_COPY_OFFSET, EXTRAFRAME_OFFSET)
                for (index in lastWord + 3 until FRAME_LENGTH + 2) seed[index] = 0
                val bits = (seedLength shl 3) + 64
                if (seed[BYTES_OFFSET] < MAX_BYTES) {
                    seed[14] = (bits ushr 32).toInt()
                    seed[15] = bits.toInt()
                } else {
                    copies[EXTRAFRAME_OFFSET + 14] = (bits ushr 32).toInt()
                    copies[EXTRAFRAME_OFFSET + 15] = bits.toInt()
                }
                nextByteIndex = HASH_BYTES_TO_USE
            }
        }
        state = NEXT_BYTES
        if (output.isEmpty()) return

        var outputIndex = 0
        var count = minOf(HASH_BYTES_TO_USE - nextByteIndex, output.size)
        if (count > 0) {
            System.arraycopy(nextBytes, nextByteIndex, output, outputIndex, count)
            nextByteIndex += count
            outputIndex += count
        }
        if (outputIndex >= output.size) return

        val remainder = seed[BYTES_OFFSET] and 0x03
        while (true) {
            if (remainder == 0) {
                seed[lastWord] = (counter ushr 32).toInt()
                seed[lastWord + 1] = counter.toInt()
                seed[lastWord + 2] = END_FLAGS[0]
            } else {
                seed[lastWord] = seed[lastWord] or ((counter ushr RIGHT1[remainder]).toInt() and MASK[remainder])
                seed[lastWord + 1] = (counter ushr RIGHT2[remainder]).toInt()
                seed[lastWord + 2] = (counter shl LEFT[remainder]).toInt() or END_FLAGS[remainder]
            }
            if (seed[BYTES_OFFSET] > MAX_BYTES) {
                copies[EXTRAFRAME_OFFSET] = seed[FRAME_LENGTH]
                copies[EXTRAFRAME_OFFSET + 1] = seed[FRAME_LENGTH + 1]
            }
            computeHash(seed)
            if (seed[BYTES_OFFSET] > MAX_BYTES) {
                System.arraycopy(seed, 0, copies, FRAME_OFFSET, FRAME_LENGTH)
                System.arraycopy(copies, EXTRAFRAME_OFFSET, seed, 0, FRAME_LENGTH)
                computeHash(seed)
                System.arraycopy(copies, FRAME_OFFSET, seed, 0, FRAME_LENGTH)
            }
            counter++
            var byteIndex = 0
            for (index in 0 until EXTRAFRAME_OFFSET) {
                val word = seed[HASH_OFFSET + index]
                nextBytes[byteIndex] = (word ushr 24).toByte()
                nextBytes[byteIndex + 1] = (word ushr 16).toByte()
                nextBytes[byteIndex + 2] = (word ushr 8).toByte()
                nextBytes[byteIndex + 3] = word.toByte()
                byteIndex += 4
            }
            nextByteIndex = 0
            count = minOf(HASH_BYTES_TO_USE, output.size - outputIndex)
            if (count > 0) {
                System.arraycopy(nextBytes, 0, output, outputIndex, count)
                outputIndex += count
                nextByteIndex += count
            }
            if (outputIndex >= output.size) return
        }
    }

    companion object {
        val END_FLAGS = intArrayOf(0x80000000.toInt(), 0x800000, 0x8000, 0x80)
        val RIGHT1 = intArrayOf(0, 40, 48, 56)
        val RIGHT2 = intArrayOf(0, 8, 16, 24)
        val LEFT = intArrayOf(0, 24, 16, 8)
        val MASK = intArrayOf(-1, 0x00FFFFFF, 0x0000FFFF, 0x000000FF)
        const val HASH_BYTES_TO_USE = 20
        const val FRAME_LENGTH = 16
        const val COUNTER_BASE = 0L
        const val HASH_COPY_OFFSET = 0
        const val EXTRAFRAME_OFFSET = 5
        const val FRAME_OFFSET = 21
        const val MAX_BYTES = 48
        const val UNDEFINED = 0
        const val SET_SEED = 1
        const val NEXT_BYTES = 2
        const val BYTES_OFFSET = 81
        const val HASH_OFFSET = 82
        const val DIGEST_LENGTH = 20
        const val H0 = 0x67452301
        val H1 = 0xEFCDAB89.toInt()
        val H2 = 0x98BADCFE.toInt()
        const val H3 = 0x10325476
        val H4 = 0xC3D2E1F0.toInt()

        fun derive(seed: ByteArray, size: Int): ByteArray {
            val derivator = LegacySha1Prng()
            derivator.setSeed(seed)
            return ByteArray(size).also(derivator::nextBytes)
        }

        fun computeHash(words: IntArray) {
            var a = words[HASH_OFFSET]
            var b = words[HASH_OFFSET + 1]
            var c = words[HASH_OFFSET + 2]
            var d = words[HASH_OFFSET + 3]
            var e = words[HASH_OFFSET + 4]
            for (index in 16 until 80) {
                val temp = words[index - 3] xor words[index - 8] xor words[index - 14] xor words[index - 16]
                words[index] = (temp shl 1) or (temp ushr 31)
            }
            for (index in 0 until 20) {
                val temp = ((a shl 5) or (a ushr 27)) + ((b and c) or (b.inv() and d)) +
                    (e + words[index] + 0x5A827999)
                e = d; d = c; c = (b shl 30) or (b ushr 2); b = a; a = temp
            }
            for (index in 20 until 40) {
                val temp = ((a shl 5) or (a ushr 27)) + (b xor c xor d) +
                    (e + words[index] + 0x6ED9EBA1)
                e = d; d = c; c = (b shl 30) or (b ushr 2); b = a; a = temp
            }
            for (index in 40 until 60) {
                val temp = ((a shl 5) or (a ushr 27)) + ((b and c) or (b and d) or (c and d)) +
                    (e + words[index] + 0x8F1BBCDC.toInt())
                e = d; d = c; c = (b shl 30) or (b ushr 2); b = a; a = temp
            }
            for (index in 60 until 80) {
                val temp = ((a shl 5) or (a ushr 27)) + (b xor c xor d) +
                    (e + words[index] + 0xCA62C1D6.toInt())
                e = d; d = c; c = (b shl 30) or (b ushr 2); b = a; a = temp
            }
            words[HASH_OFFSET] += a
            words[HASH_OFFSET + 1] += b
            words[HASH_OFFSET + 2] += c
            words[HASH_OFFSET + 3] += d
            words[HASH_OFFSET + 4] += e
        }

        fun updateHash(words: IntArray, input: ByteArray, from: Int, to: Int) {
            var index = words[BYTES_OFFSET]
            var inputIndex = from
            var wordIndex = index shr 2
            var byteIndex = index and 0x03
            words[BYTES_OFFSET] = (index + to - from + 1) and 63
            if (byteIndex != 0) {
                while (inputIndex <= to && byteIndex < 4) {
                    words[wordIndex] = words[wordIndex] or
                        ((input[inputIndex].toInt() and 0xFF) shl ((3 - byteIndex) shl 3))
                    inputIndex++
                    byteIndex++
                }
                if (byteIndex == 4) {
                    wordIndex++
                    if (wordIndex == 16) {
                        computeHash(words)
                        wordIndex = 0
                    }
                }
                if (inputIndex > to) return
            }
            val fullWords = (to - inputIndex + 1) shr 2
            repeat(fullWords) {
                words[wordIndex] = ((input[inputIndex].toInt() and 0xFF) shl 24) or
                    ((input[inputIndex + 1].toInt() and 0xFF) shl 16) or
                    ((input[inputIndex + 2].toInt() and 0xFF) shl 8) or
                    (input[inputIndex + 3].toInt() and 0xFF)
                inputIndex += 4
                wordIndex++
                if (wordIndex == 16) {
                    computeHash(words)
                    wordIndex = 0
                }
            }
            val remaining = to - inputIndex + 1
            if (remaining != 0) {
                var word = (input[inputIndex].toInt() and 0xFF) shl 24
                if (remaining != 1) {
                    word = word or ((input[inputIndex + 1].toInt() and 0xFF) shl 16)
                    if (remaining != 2) word = word or ((input[inputIndex + 2].toInt() and 0xFF) shl 8)
                }
                words[wordIndex] = word
            }
        }
    }
}
