package com.tunastream.home

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/** TunaHome's key is the one the TV's debugging connection expects: adb's own layout, and its signature. */
class TvShellKeyTest {
    @Test fun publicKeyMatchesAdbsOwn() {
        // A public key made by adb itself (adb keygen), throwaway, for comparing with
        val text = javaClass.classLoader!!.getResource("adb_reference_key.pub")!!.readText().trim()
        val adb = Base64.getDecoder().decode(text.substringBefore(' '))
        val b = ByteBuffer.wrap(adb).order(ByteOrder.LITTLE_ENDIAN)
        val words = b.int
        b.int // n0inv: worked out again from the modulus below
        val modulus = ByteArray(words * 4).also { b.get(it) }
        b.position(b.position() + words * 4) // rr: worked out again too
        val exponent = b.int
        val n = BigInteger(1, modulus.reversedArray())
        val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, BigInteger.valueOf(exponent.toLong()))) as RSAPublicKey
        assertArrayEquals(adb, TvShell.publicKeyBytes(key))
    }

    @Test fun signatureIsWhatAdbChecks() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val token = ByteArray(20) { (it * 7).toByte() }
        val signature = TvShell.sign(pair, token)
        // adbd checks RSA PKCS#1 v1.5 over SHA-1's DigestInfo and the token, as if the token were the digest
        val digestInfo = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
        val check = Signature.getInstance("NONEwithRSA").apply {
            initVerify(pair.public)
            update(digestInfo + token)
        }
        assertTrue(check.verify(signature))
    }
}
