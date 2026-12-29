package com.openminis.app.laptop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaptopProofTest {

    private val token = "pairing-token-123"
    private val nonce = "6f1c2f0e-0000-4000-8000-000000000000"

    @Test
    fun correctProofPasses() {
        assertTrue(LaptopProof.matches(LaptopProof.hmacHex(token, nonce), nonce, listOf(token)))
    }

    @Test
    fun wrongTokenIsRefused() {
        val proof = LaptopProof.hmacHex("some-other-token", nonce)
        assertFalse(LaptopProof.matches(proof, nonce, listOf(token)))
    }

    @Test
    fun missingProofIsRefused() {
        assertFalse(LaptopProof.matches("", nonce, listOf(token)))
        assertFalse(LaptopProof.matches("   ", nonce, listOf(token)))
    }

    @Test
    fun proofForAnotherNonceIsRefused() {
        val proof = LaptopProof.hmacHex(token, "another-nonce")
        assertFalse(LaptopProof.matches(proof, nonce, listOf(token)))
    }

    @Test
    fun noKeysIsRefused() {
        assertFalse(LaptopProof.matches(LaptopProof.hmacHex(token, nonce), nonce, emptyList()))
    }

    @Test
    fun anyHeldKeyIsEnough() {
        assertTrue(LaptopProof.matches(LaptopProof.hmacHex("second", nonce), nonce,
            listOf("first", "second")))
    }
}
