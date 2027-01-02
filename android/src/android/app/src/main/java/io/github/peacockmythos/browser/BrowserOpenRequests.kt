package io.github.peacockmythos.browser

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A tapped http(s) link in chat opens in the app's own browser sheet —
 * the same visible browser the agent drives — instead of leaving the
 * app. Markdown rendering has no ViewModel, so the tap travels through
 * here and the chat screen collects it. [request] returns false when no
 * chat screen is collecting, so the caller can fall back to the system
 * browser and the tap is never dead.
 */
object BrowserOpenRequests {
    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val requests: SharedFlow<String> = _requests.asSharedFlow()

    fun request(url: String): Boolean {
        if (_requests.subscriptionCount.value == 0) return false
        return _requests.tryEmit(url)
    }
}
