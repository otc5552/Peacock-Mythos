package com.openminis.app.laptop

import com.openminis.app.data.model.LaptopEndpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class LaptopAddressTest {
    @Test fun retiredAddressesResolveToFixedOnly() {
        val old = listOf(
            "https://atlanta-enforcement-bracket-tim.trycloudflare.com",
            "https://old.example.ts.net",
            "http://192.168.1.20:8080",
            "https://peacock-bridge.example",
        )
        for (address in old) {
            assertEquals(LaptopAddress.FIXED, LaptopAddress.sanitize(address))
            assertEquals(LaptopAddress.FIXED, LaptopEndpoint.resolve(address))
            assertEquals(LaptopAddress.FIXED + "/v1", LaptopEndpoint.resolve("$address/v1"))
        }
        LaptopAddress.learn(old.first())
        assertEquals(LaptopAddress.FIXED, LaptopAddress.current())
        assertEquals(LaptopAddress.FIXED, LaptopEndpoint.refreshBlocking())
    }

    @Test fun unrelatedProviderIsUntouched() {
        assertEquals(
            "https://api.openai.com/v1",
            LaptopEndpoint.resolve("https://api.openai.com/v1"),
        )
    }
}
