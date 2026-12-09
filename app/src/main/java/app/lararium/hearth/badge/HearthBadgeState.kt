package app.lararium.hearth.badge

import android.content.Context
import app.lararium.hearth.Endpoint
import app.lararium.hearth.LarariumClient
import app.lararium.security.SecureKeyManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the pending-approval count shown on the home screen.
 * [BadgeLogic.NO_BADGE] (-1) means unknown / not paired; no badge is displayed.
 */
object HearthBadgeState {

    private val _pending = MutableStateFlow(BadgeLogic.NO_BADGE)
    val pending: StateFlow<Int> = _pending.asStateFlow()

    private val tracker = BadgeLogic.Tracker()

    private fun publishLocked() {
        _pending.value = tracker.display()
    }

    /**
     * Publishes a freshly polled card list (issue #169: the watcher just fetched the
     * authoritative card list, so the badge should reflect it immediately).
     */
    @Synchronized
    fun publish(cardIds: Collection<String>) {
        tracker.snapshot(cardIds)
        publishLocked()
    }

    /** A live card event: the card is (still) pending (issue #161). */
    @Synchronized
    fun onCardPending(id: String) {
        tracker.upsert(id)
        publishLocked()
    }

    /** A live card event: the card settled or expired (issue #161). */
    @Synchronized
    fun onCardGone(id: String) {
        tracker.gone(id)
        publishLocked()
    }

    /**
     * Fetches the current card list. A failed or unreadable refresh no longer keeps the
     * last count forever: after [BadgeLogic.FAILURE_THRESHOLD] consecutive failures the
     * badge reports unknown (issue #161). Being unpaired clears it.
     */
    suspend fun refresh(context: Context) {
        val ep = SecureKeyManager(context.applicationContext).getHearthEndpoint()
        if (ep == null) {
            clear()
            return
        }
        try {
            val raw = LarariumClient(Endpoint(ep.first, ep.second, ep.third)).custosCards()
            val ids = BadgeLogic.pendingIds(raw)
            if (ids != null) publish(ids) else refreshFailed()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            refreshFailed()
        }
    }

    @Synchronized
    private fun refreshFailed() {
        tracker.refreshFailed()
        publishLocked()
    }

    @Synchronized
    private fun clear() {
        tracker.reset()
        publishLocked()
    }
}
