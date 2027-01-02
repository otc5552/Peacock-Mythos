package com.openminis.app

import org.junit.Assert.assertEquals
import org.junit.Test

class RequestSignerTest {
    @Test fun canonicalMatchesServer() {
        assertEquals(
            "PM1\ns\nPOST\n/a\n1\nn\nba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            RequestSigner.canonical("s", "POST", "/a", "1", "n", "abc".toByteArray()),
        )
    }
}
