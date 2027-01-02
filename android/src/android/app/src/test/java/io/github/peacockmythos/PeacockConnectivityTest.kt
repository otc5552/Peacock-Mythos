package io.github.peacockmythos

import io.github.peacockmythos.PeacockConnectivity.Failure
import io.github.peacockmythos.PeacockConnectivity.Gate
import io.github.peacockmythos.PeacockConnectivity.InstanceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeacockConnectivityTest {

    @Test fun authFailuresAreClassifiedSeparately() {
        assertEquals(Failure.AuthMissing, PeacockConnectivity.classify(401, hasToken = false))
        assertEquals(Failure.AuthRejected, PeacockConnectivity.classify(401, hasToken = true))
        assertEquals(Failure.Forbidden, PeacockConnectivity.classify(403, hasToken = true))
        assertEquals(Failure.Forbidden, PeacockConnectivity.classify(403, hasToken = false))
        assertEquals(Failure.Connection, PeacockConnectivity.classify(null, hasToken = true, networkFailure = true))
        assertEquals(Failure.Connection, PeacockConnectivity.classify(0, hasToken = true))
        assertEquals(Failure.Connection, PeacockConnectivity.classify(503, hasToken = true))
        assertEquals(Failure.Other, PeacockConnectivity.classify(400, hasToken = true))
    }

    @Test fun arabicMessagesNeverSayInvalidApiKey() {
        for (failure in Failure.entries) {
            val message = PeacockConnectivity.arabicMessage(failure)
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("Invalid API key", ignoreCase = true))
            assertTrue(message.any { it in '\u0600'..'\u06FF' })
        }
        val distinct = Failure.entries.map { PeacockConnectivity.arabicMessage(it) }.toSet()
        assertEquals(Failure.entries.size, distinct.size)
    }

    @Test fun gateBlocksSendWithoutAddressOrToken() {
        assertEquals(Gate.NoAddress, PeacockConnectivity.gate(null, "real-token"))
        assertEquals(Gate.NoAddress, PeacockConnectivity.gate("", "real-token"))
        assertEquals(Gate.NoAddress, PeacockConnectivity.gate("http://127.0.0.1:8080", "real-token"))
        assertEquals(Gate.NoAddress, PeacockConnectivity.gate("http://localhost:8080", "real-token"))
        assertEquals(Gate.NoToken, PeacockConnectivity.gate("https://desktop-o73us63.tail49a8a8.ts.net", null))
        assertEquals(Gate.NoToken, PeacockConnectivity.gate("https://desktop-o73us63.tail49a8a8.ts.net", ""))
        assertEquals(Gate.NoToken, PeacockConnectivity.gate("https://desktop-o73us63.tail49a8a8.ts.net", "dummy"))
        assertEquals(Gate.Ready, PeacockConnectivity.gate("https://desktop-o73us63.tail49a8a8.ts.net", "real-token"))
        assertEquals(Gate.Ready, PeacockConnectivity.gate("http://100.64.0.1:8080", "real-token"))
    }

    private fun info(
        id: String,
        token: Boolean = false,
        url: String? = "https://desktop-o73us63.tail49a8a8.ts.net",
        peacockModel: Boolean = true,
        label: String = "Peacock Mythos 4.5",
        laptopUrl: Boolean = true,
    ) = InstanceInfo(id, label, url, token, peacockModel, laptopUrl)

    @Test fun mergeAdoptsRealTokenAndRemovesDuplicates() {
        val plan = PeacockConnectivity.planMerge(
            listOf(
                info(PeacockConnectivity.FIXED_INSTANCE_ID, token = false, url = null),
                info("uuid-dummy", token = false),
                info("uuid-real", token = true),
                info("user-openai", token = true, peacockModel = false, label = "OpenAI", laptopUrl = false),
            ),
        )
        assertEquals(listOf("uuid-dummy", "uuid-real"), plan.removeIds)
        assertEquals("uuid-real", plan.adoptTokenFrom)
        assertEquals("uuid-real", plan.adoptAddressFrom)
        assertFalse(plan.createFixed)
    }

    @Test fun mergeCreatesFixedWhenOnlyDuplicatesExist() {
        val plan = PeacockConnectivity.planMerge(listOf(info("uuid-only", token = true)))
        assertTrue(plan.createFixed)
        assertEquals(listOf("uuid-only"), plan.removeIds)
        assertEquals("uuid-only", plan.adoptTokenFrom)
    }

    @Test fun mergeIsNoopWhenOnlyFixedExists() {
        val plan = PeacockConnectivity.planMerge(
            listOf(info(PeacockConnectivity.FIXED_INSTANCE_ID, token = true)),
        )
        assertTrue(plan.removeIds.isEmpty())
        assertFalse(plan.createFixed)
        assertNull(plan.adoptTokenFrom)
    }

    @Test fun turnGuardClaimsOnceAndRejectsDuplicateRetry() {
        val guard = PeacockTurnGuard()
        val first = guard.tryBegin()
        assertNotNull(first)
        // A second send / retry tap while the turn runs claims nothing.
        assertNull(guard.tryBegin())
        assertNull(guard.tryBegin())
        assertTrue(guard.isCurrent(first!!))
        assertTrue(guard.finish(first))
        val second = guard.tryBegin()
        assertNotNull(second)
        assertNotEquals(first.requestId, second!!.requestId)
        assertTrue(second.generation > first.generation)
    }

    @Test fun staleTurnCannotFinishOrWriteAfterStop() {
        val guard = PeacockTurnGuard()
        val stopped = guard.tryBegin()!!
        guard.bindMessage("assistant_1")
        assertFalse(guard.isStaleMessage("assistant_1"))
        guard.cancel()
        assertTrue(guard.isStaleMessage("assistant_1"))
        assertFalse(guard.isCurrent(stopped))
        val next = guard.tryBegin()!!
        guard.bindMessage("assistant_2")
        // The stopped turn finishing late must not release the new turn.
        assertFalse(guard.finish(stopped))
        assertTrue(guard.isCurrent(next))
        assertTrue(guard.isStaleMessage("assistant_1"))
        assertFalse(guard.isStaleMessage("assistant_2"))
        // History / unbound messages are never stale.
        assertFalse(guard.isStaleMessage("assistant_old_history"))
    }

    @Test fun requestIdsAreUuids() {
        val guard = PeacockTurnGuard()
        val turn = guard.tryBegin()!!
        assertEquals(turn.requestId, java.util.UUID.fromString(turn.requestId).toString())
    }
}
