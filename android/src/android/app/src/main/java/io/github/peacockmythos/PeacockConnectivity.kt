package io.github.peacockmythos

import java.util.UUID

/**
 * Peacock Mythos connectivity rules, pure and unit-testable.
 *
 * One fixed laptop instance, honest auth/connection classification in Arabic,
 * a send gate (no address / no token = no send), and a per-turn guard
 * (request id + generation) so a stopped or superseded turn can never write
 * into the chat again, show a second thinking indicator, or be sent twice.
 */
object PeacockConnectivity {

    /** The one and only laptop provider instance id. Never a random UUID. */
    const val FIXED_INSTANCE_ID = "peacock-laptop-model"
    const val MODEL_ID = "peacock-mythos-4.4"

    /** The one declared context window / output cap for the Peacock
     *  model, used by every seeding and load path. Two different values
     *  (16384 on one load path, 32768 on another) made compaction fire
     *  at different times depending on which thread loaded first. */
    const val CONTEXT_WINDOW = 32768
    const val MAX_OUTPUT_TOKENS = 8192

    /** Placeholder key an old build seeded; it is not a credential. */
    const val DUMMY_KEY = "dummy"

    fun hasRealToken(token: String?): Boolean =
        !token.isNullOrBlank() && token.trim() != DUMMY_KEY

    /** Loopback on the phone is the phone itself, not the laptop. */
    fun hasUsableAddress(address: String?): Boolean {
        val a = address?.trim()?.trimEnd('/').orEmpty()
        if (a.isBlank()) return false
        val host = a.substringAfter("://", a).substringBefore('/').substringBefore(':')
        return host.isNotBlank() && host != "127.0.0.1" && host != "localhost" && host != "::1"
    }

    enum class Failure { AuthMissing, AuthRejected, Forbidden, Connection, Other }

    /**
     * Classify a laptop-bridge failure. 401 with no real token is a missing
     * pairing, 401 with a token is a rejected pairing, 403 is forbidden
     * (paired but not allowed), and a transport failure is a connection
     * problem — four different fixes, never one "Invalid API key".
     */
    fun classify(statusCode: Int?, hasToken: Boolean, networkFailure: Boolean = false): Failure = when {
        networkFailure || statusCode == null || statusCode <= 0 -> Failure.Connection
        statusCode == 401 && !hasToken -> Failure.AuthMissing
        statusCode == 401 -> Failure.AuthRejected
        statusCode == 403 -> Failure.Forbidden
        statusCode in 500..599 || statusCode == 408 || statusCode == 429 -> Failure.Connection
        else -> Failure.Other
    }

    fun arabicMessage(failure: Failure): String = when (failure) {
        Failure.AuthMissing ->
            "لسه الربط بيخلص، فالرسالة ما اتبعتش. استنى ثواني وجرّب تاني."
        Failure.AuthRejected ->
            "الربط القديم اترفض، فالرسالة ما اتبعتش. التطبيق هيحاول يعمل ربط جديد — وافق على الربط وبعدين ابعت تاني."
        Failure.Forbidden ->
            "الطلب ده مش مسموح بيه من الموبايل ده. راجع صلاحيات الربط وبعدين جرّب تاني."
        Failure.Connection ->
            "مش قادر أوصل دلوقتي، فالرسالة ما اتبعتش. اتأكد إن النت شغال وبعدين جرّب تاني."
        Failure.Other ->
            "حصلت مشكلة والرسالة ما اتبعتش. جرّب تاني، ولو اتكررت راجع حالة الربط من الإعدادات."
    }

    enum class Gate { Ready, NoAddress, NoToken }

    /** No send without a real address and a real token. */
    fun gate(address: String?, token: String?): Gate = when {
        !hasUsableAddress(address) -> Gate.NoAddress
        !hasRealToken(token) -> Gate.NoToken
        else -> Gate.Ready
    }

    fun gateMessage(gate: Gate): String = when (gate) {
        Gate.Ready -> ""
        Gate.NoAddress ->
            "لسه الربط بيخلص، فالرسالة ما اتبعتش وهي محفوظة زي ما هي. استنى ثواني وجرّب تاني."
        Gate.NoToken -> arabicMessage(Failure.AuthMissing)
    }

    /** What the migration needs to know about one stored instance. */
    data class InstanceInfo(
        val id: String,
        val label: String,
        val baseUrl: String?,
        val hasRealToken: Boolean,
        val hasPeacockModel: Boolean,
        val isLaptopUrl: Boolean,
    )

    fun isPeacockInstance(info: InstanceInfo): Boolean =
        info.id == FIXED_INSTANCE_ID ||
            (info.hasPeacockModel && (info.isLaptopUrl || info.label.contains("Peacock", ignoreCase = true)))

    data class MergePlan(
        /** Instances to remove after their useful parts are adopted. */
        val removeIds: List<String>,
        /** Instance to adopt the address from when the fixed one has none. */
        val adoptAddressFrom: String?,
        /** Instance to adopt the real token from when the fixed one has none. */
        val adoptTokenFrom: String?,
        /** True when no fixed instance exists yet and one must be created. */
        val createFixed: Boolean,
    )

    /**
     * Merge every duplicate Peacock instance into the fixed one. A duplicate
     * with a real token wins over the dummy-seeded one; nothing is adopted
     * from an instance that is not Peacock's.
     */
    fun planMerge(instances: List<InstanceInfo>): MergePlan {
        val peacock = instances.filter(::isPeacockInstance)
        val fixed = peacock.firstOrNull { it.id == FIXED_INSTANCE_ID }
        val duplicates = peacock.filter { it.id != FIXED_INSTANCE_ID }
        if (duplicates.isEmpty()) {
            return MergePlan(emptyList(), null, null, createFixed = false)
        }
        val best = duplicates.sortedWith(
            compareByDescending<InstanceInfo> { it.hasRealToken }
                .thenByDescending { hasUsableAddress(it.baseUrl) },
        )
        return MergePlan(
            removeIds = duplicates.map { it.id },
            adoptAddressFrom = if (fixed == null || !hasUsableAddress(fixed.baseUrl)) {
                best.firstOrNull { hasUsableAddress(it.baseUrl) }?.id
            } else null,
            adoptTokenFrom = if (fixed == null || !fixed.hasRealToken) {
                best.firstOrNull { it.hasRealToken }?.id
            } else null,
            createFixed = fixed == null,
        )
    }
}

/**
 * One active turn at a time. Each turn gets a UUID request id and a
 * generation; Stop (or a newer turn) bumps the generation, after which
 * writes bound to the old generation are stale and must be dropped.
 * All operations are synchronized: a double tap / double retry can claim
 * the turn only once.
 */
class PeacockTurnGuard {

    data class Turn(val requestId: String, val generation: Long)

    private var generation = 0L
    private var active: Turn? = null
    private val messageGenerations = mutableMapOf<String, Long>()

    /** Claim the turn slot. Null when a turn is already active (no duplicate send). */
    @Synchronized
    fun tryBegin(): Turn? {
        if (active != null) return null
        generation += 1
        return Turn(UUID.randomUUID().toString(), generation).also { active = it }
    }

    /** The active turn, if any. */
    @Synchronized
    fun activeTurn(): Turn? = active

    @Synchronized
    fun isCurrent(turn: Turn): Boolean = active?.generation == turn.generation

    /** Normal end. A stale turn finishing late cannot release a newer turn. */
    @Synchronized
    fun finish(turn: Turn): Boolean {
        if (active?.generation != turn.generation) return false
        active = null
        return true
    }

    /** Release whatever is active (streaming flag went idle). */
    @Synchronized
    fun finishActive() {
        active = null
    }

    /** Stop: invalidate the active turn so its late writes are stale. */
    @Synchronized
    fun cancel(): Turn? {
        val stopped = active
        active = null
        generation += 1
        return stopped
    }

    /** Bind an assistant bubble to the active turn's generation. */
    @Synchronized
    fun bindMessage(messageId: String) {
        active?.let { messageGenerations[messageId] = it.generation }
    }

    /**
     * True when [messageId] belongs to a turn that is no longer active
     * (stopped or superseded): its streaming writes must be dropped.
     * Unbound messages (history, other runtimes) are never stale.
     */
    @Synchronized
    fun isStaleMessage(messageId: String): Boolean {
        val bound = messageGenerations[messageId] ?: return false
        return active?.generation != bound
    }

    /** Forget bindings for messages that left the chat. */
    @Synchronized
    fun forgetMessages(ids: Collection<String>) {
        ids.forEach { messageGenerations.remove(it) }
    }
}
