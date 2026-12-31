package com.atlas.app.crypto

import com.atlas.app.tr

import com.atlas.app.R

import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter

/**
 * XChaCha20-Poly1305 built from HChaCha20 + IETF ChaCha20-Poly1305.
 *
 * BouncyCastle ships ChaCha20-Poly1305 (12-byte nonce) but not the extended
 * 24-byte-nonce XChaCha20-Poly1305 construction. HChaCha20 derives a subkey
 * from the first 16 nonce bytes, then the remaining 8 nonce bytes are used as
 * the last 8 bytes of the 12-byte ChaCha20-Poly1305 nonce (prefixed by four
 * zero bytes).
 */
object XChaCha20Poly1305 {
  const val KEY_LEN = 32
  const val NONCE_LEN = 24
  const val TAG_LEN = 16

  fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
    require(key.size == KEY_LEN) { "key must be $KEY_LEN bytes" }
    require(nonce.size == NONCE_LEN) { "nonce must be $NONCE_LEN bytes" }
    val (subkey, nonce12) = deriveSubkeyAndNonce(key, nonce)
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(true, AEADParameters(KeyParameter(subkey), TAG_LEN * 8, nonce12, aad))
      val out = ByteArray(cipher.getOutputSize(plaintext.size))
      var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
      len += cipher.doFinal(out, len)
      out.copyOf(len)
    } finally {
      subkey.fill(0)
    }
  }

  fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
    require(key.size == KEY_LEN) { "key must be $KEY_LEN bytes" }
    require(nonce.size == NONCE_LEN) { "nonce must be $NONCE_LEN bytes" }
    val (subkey, nonce12) = deriveSubkeyAndNonce(key, nonce)
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(false, AEADParameters(KeyParameter(subkey), TAG_LEN * 8, nonce12, aad))
      val out = ByteArray(cipher.getOutputSize(ciphertext.size))
      var len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
      len += cipher.doFinal(out, len)
      out.copyOf(len)
    } catch (e: Exception) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_authentication_failed_wrong_passphrase_o_24a6fb29))
    } finally {
      subkey.fill(0)
    }
  }

  private fun deriveSubkeyAndNonce(key: ByteArray, nonce24: ByteArray): Pair<ByteArray, ByteArray> {
    val nonce16 = nonce24.copyOfRange(0, 16)
    val subkey = hChaCha20(key, nonce16)
    val nonce12 = ByteArray(12)
    System.arraycopy(nonce24, 16, nonce12, 4, 8)
    return subkey to nonce12
  }

  /** HChaCha20 as specified in draft-irtf-cfrg-xchacha. */
  internal fun hChaCha20(key: ByteArray, nonce16: ByteArray): ByteArray {
    require(key.size == KEY_LEN)
    require(nonce16.size == 16)
    val state = IntArray(16)
    state[0] = 0x61707865
    state[1] = 0x3320646e
    state[2] = 0x79622d32
    state[3] = 0x6b206574
    for (i in 0 until 8) state[4 + i] = leInt(key, i * 4)
    for (i in 0 until 4) state[12 + i] = leInt(nonce16, i * 4)

    repeat(10) {
      quarterRound(state, 0, 4, 8, 12)
      quarterRound(state, 1, 5, 9, 13)
      quarterRound(state, 2, 6, 10, 14)
      quarterRound(state, 3, 7, 11, 15)
      quarterRound(state, 0, 5, 10, 15)
      quarterRound(state, 1, 6, 11, 12)
      quarterRound(state, 2, 7, 8, 13)
      quarterRound(state, 3, 4, 9, 14)
    }

    val out = ByteArray(32)
    writeLeInt(out, 0, state[0])
    writeLeInt(out, 4, state[1])
    writeLeInt(out, 8, state[2])
    writeLeInt(out, 12, state[3])
    writeLeInt(out, 16, state[12])
    writeLeInt(out, 20, state[13])
    writeLeInt(out, 24, state[14])
    writeLeInt(out, 28, state[15])
    return out
  }

  private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
    s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 16)
    s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 12)
    s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 8)
    s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 7)
  }

  private fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

  private fun leInt(src: ByteArray, offset: Int): Int {
    return (src[offset].toInt() and 0xff) or
      ((src[offset + 1].toInt() and 0xff) shl 8) or
      ((src[offset + 2].toInt() and 0xff) shl 16) or
      ((src[offset + 3].toInt() and 0xff) shl 24)
  }

  private fun writeLeInt(dst: ByteArray, offset: Int, value: Int) {
    dst[offset] = (value and 0xff).toByte()
    dst[offset + 1] = ((value ushr 8) and 0xff).toByte()
    dst[offset + 2] = ((value ushr 16) and 0xff).toByte()
    dst[offset + 3] = ((value ushr 24) and 0xff).toByte()
  }
}
