package app.lararium.hearth.badge

import app.lararium.hearth.watch.WatchLogic
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Kotlin logic for the pending-approvals badge. Zero android.* dependencies.
 */
object BadgeLogic {

    const val NO_BADGE = -1

    /**
     * Counts pending cards in a /v1/custos/cards body by reusing [WatchLogic.parseCards].
     * Returns null when the body is not a recognisable cards payload, so callers can
     * keep the last-known count instead of showing 0.
     */
    fun countPending(raw: String): Int? = pendingIds(raw)?.size

    /** Ids of the pending cards in a cards body, or null when the body is not recognisable. */
    fun pendingIds(raw: String): List<String>? {
        val trimmed = raw.trim()
        val recognisable = try {
            if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
                true
            } else {
                JSONObject(trimmed).optJSONArray("cards") != null
            }
        } catch (_: Exception) {
            false
        }
        return if (recognisable) WatchLogic.parseCards(trimmed).map { it.id } else null
    }

    /** Badge label for the shield icon: "1".."9", "9+" beyond; null when no badge should show. */
    fun badgeText(count: Int): String? = when {
        count <= 0 -> null
        count > 9 -> "9+"
        else -> count.toString()
    }

    /** Consecutive failed refreshes after which the last-known count is no longer trusted. */
    const val FAILURE_THRESHOLD = 3

    /**
     * Tracks the pending-approval set behind the badge so it can follow live card events
     * and cannot keep lying when the hearth can't be reached (issue #161).
     *
     *  - A successful snapshot (poll or live) replaces the set and resets the failure count.
     *  - Live upserts and `gone` events adjust the set between snapshots, so a card that
     *    settles or expires clears the badge immediately instead of at the next poll.
     *  - After [FAILURE_THRESHOLD] consecutive failed refreshes the count is reported as
     *    [NO_BADGE] (unknown) instead of the last-known value: a badge that can't tell
     *    "none pending" from "couldn't check" must not claim either.
     */
    class Tracker(private val failureThreshold: Int = FAILURE_THRESHOLD) {
        private val ids = LinkedHashSet<String>()
        private var failures = 0
        private var known = false

        fun snapshot(cards: Collection<String>) {
            ids.clear()
            ids.addAll(cards)
            failures = 0
            known = true
        }

        fun upsert(id: String) {
            ids.add(id)
            failures = 0
            known = true
        }

        fun gone(id: String) {
            ids.remove(id)
        }

        fun refreshFailed() {
            failures++
        }

        fun reset() {
            ids.clear()
            failures = 0
            known = false
        }

        /** Count to display; [NO_BADGE] when nothing is known or the hearth can't be checked. */
        fun display(): Int = when {
            !known -> NO_BADGE
            failures >= failureThreshold -> NO_BADGE
            else -> ids.size
        }
    }

    /** Plural category used by plurals.xml for the home banner. */
    fun pluralCategory(count: Int): String = if (count == 1) "one" else "other"
}
