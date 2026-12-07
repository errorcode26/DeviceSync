package com.devicesync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloudCryptoTest {

    private val salt = ByteArray(16) { (it + 1).toByte() }

    @Test
    fun roundTripPreservesText() {
        val plain = "DS1|device=Phone|H|42|Show: Episode|1700000000000"
        val wrapped = CloudCrypto.wrapWith("correct horse", salt, plain)
        assertTrue(wrapped.startsWith("DSENC1:"))
        assertEquals(plain, CloudCrypto.unwrapWith("correct horse", wrapped))
    }

    @Test
    fun roundTripHandlesUnicodeAndNewlines() {
        val plain = "H|7|Бегущий по лезвию — 第1話\nH|8|Amélie\r\n"
        val wrapped = CloudCrypto.wrapWith("pässwörd", salt, plain)
        assertEquals(plain, CloudCrypto.unwrapWith("pässwörd", wrapped))
    }

    @Test
    fun plaintextIsPassedThroughUntouched() {
        val plain = "DS1|device=TV"
        assertEquals(plain, CloudCrypto.unwrapWith("anything", plain))
    }

    @Test
    fun wrongPassphraseReturnsNull() {
        val wrapped = CloudCrypto.wrapWith("right", salt, "secret payload")
        assertNull(CloudCrypto.unwrapWith("wrong", wrapped))
    }

    @Test
    fun tamperedCiphertextReturnsNull() {
        val wrapped = CloudCrypto.wrapWith("pass", salt, "payload")
        val prefix = "DSENC1:" + Base64Codec.encode(salt) + ":"
        val blob = Base64Codec.decode(wrapped.removePrefix(prefix))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 0x01).toByte()
        val tampered = prefix + Base64Codec.encode(blob)
        assertNull(CloudCrypto.unwrapWith("pass", tampered))
    }

    @Test
    fun samePlaintextWrapsDifferentlyEachTime() {
        val a = CloudCrypto.wrapWith("pass", salt, "same")
        val b = CloudCrypto.wrapWith("pass", salt, "same")
        assertNotEquals(a, b)
        assertEquals("same", CloudCrypto.unwrapWith("pass", a))
        assertEquals("same", CloudCrypto.unwrapWith("pass", b))
    }

    @Test
    fun saltTravelsWithTheBlob() {
        val otherSalt = ByteArray(16) { (it + 9).toByte() }
        val wrapped = CloudCrypto.wrapWith("pass", otherSalt, "portable")
        assertEquals("portable", CloudCrypto.unwrapWith("pass", wrapped))
    }

    @Test
    fun malformedBlobReturnsNull() {
        assertNull(CloudCrypto.unwrapWith("pass", "DSENC1:notbase64:alsonot"))
        assertNull(CloudCrypto.unwrapWith("pass", "DSENC1:"))
    }
}
