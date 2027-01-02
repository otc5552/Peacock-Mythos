package com.openminis.app.laptop

/**
 * Which runtime is answering the phone's chat, and what it can reach.
 *
 * The point is honesty in the chat itself: the in-app runtime has no GitHub or Gmail tool, so a
 * model answering there cannot touch his accounts and must not be left to improvise a refusal.
 * The app knows which runtime it is on, so the app says it - in Arabic, under the composer.
 */
sealed interface LaptopRuntimeState {

    /** Paired, and the bridge answered: the turn runs in the laptop runtime, with its tools. */
    data class Paired(val name: String) : LaptopRuntimeState

    /** Paired, but the runtime behind the bridge is down: the tools exist and are unreachable. */
    data class Down(val name: String) : LaptopRuntimeState

    /** No QR pairing, but the model itself is the laptop bridge over Tailscale: the
     *  peacock-laptop skill reaches the laptop browser and his accounts from the app. */
    data object TailscaleBridge : LaptopRuntimeState

    /** No laptop: the turn runs in the app, which has no account tools. */
    data object NotPaired : LaptopRuntimeState

    // Peacock Mythos: no usable address or no pairing token yet. This is
    // not "connected" and not merely "down": the fix is pairing, and the
    // line says which piece is missing.
    data class NeedsPairing(val reason: String) : LaptopRuntimeState

    /** What the composer line says. One sentence, no jargon, no false comfort. */
    fun line(): String = when (this) {
        // Peacock Mythos: one short honest line. The old line promised
        // account tools to every install, including public users who
        // have none, and buried the only fact that matters here.
        is Paired -> "متصل · جاهز"
        is Down -> "غير متصل دلوقتي"
        TailscaleBridge -> "متصل · جاهز"
        NotPaired ->
            "أدوات حسابك (GitHub وGmail) مش متاحة هنا. اربط حسابك من الإعدادات ← حساباتك."
        // Peacock Mythos: honest pre-pairing state, never "متصل · جاهز".
        is NeedsPairing -> reason
    }

    /** Whether a turn sent now could touch the user's accounts at all. */
    val canReachAccounts: Boolean get() = this is Paired || this is TailscaleBridge

    companion object {
        /**
         * The state from a pairing name and the bridge's answer to the authenticated probe.
         *
         * A pairing with no answer is [Down], never [NotPaired]: the difference matters, because
         * the fix is different (wake the laptop, start the bridge) and because a silent fall back
         * to the in-app runtime would change which tools exist without telling anyone.
         */
        fun from(
            pairingName: String?,
            info: LaptopResult?,
            tailscaleBridge: Boolean = false,
        ): LaptopRuntimeState {
            val name = pairingName?.takeIf { it.isNotBlank() }
                ?: return if (tailscaleBridge) TailscaleBridge else NotPaired
            return when (info) {
                is LaptopResult.Ok -> Paired(name)
                // A rejected token is a pairing problem with its own fix
                // (the app re-pairs by itself); calling it "غير متصل"
                // sent the user hunting for a connection fault.
                is LaptopResult.Failed ->
                    if (info.code == 401 || info.code == 403) {
                        NeedsPairing(info.message)
                    } else {
                        Down(name)
                    }
                null -> Down(name)
            }
        }
    }
}
