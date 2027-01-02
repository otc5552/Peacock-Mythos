package com.openminis.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SignedDeviceTest {
    @Test fun pairingTextIsParsedStrictly() {
        assertEquals("abc" to "d-e_f", SignedDevice.parsePairing("  abc.d-e_f \n"))
        assertNull(SignedDevice.parsePairing("abc"))
        assertNull(SignedDevice.parsePairing("abc."))
        assertNull(SignedDevice.parsePairing("a.b.c"))
    }
}
