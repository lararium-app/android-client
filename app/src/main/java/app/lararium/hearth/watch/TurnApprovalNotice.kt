package app.lararium.hearth.watch

import org.json.JSONObject

/**
 * Pure logic for notifying the user about an approval that a turn is waiting on
 * while the app is not on screen (issue #164). Zero android.* dependencies.
 *
 * A turn's `approval_request` event arrives on the live stream the app already holds
 * open for the turn, so it is the one moment a locked or backgrounded phone can learn
 * about the approval without waiting for the periodic background poll.
 */
object TurnApprovalNotice {

    /**
     * Builds the card for an `approval_request` event payload, in the same shape the
     * pending-cards endpoint serves for turn approvals (no custody cell / credential),
     * so the card id matches and one notification id covers both delivery paths.
     * Returns null when the payload carries no approval id.
     */
    fun cardFrom(raw: JSONObject): CardInfo? {
        val id = raw.optString("approval_id", "").trim()
        if (id.isEmpty()) return null
        return CardInfo(
            id = id,
            cell = "",
            cred = "",
            dest = "",
            tool = raw.optString("name", ""),
            review = raw.optString("args_summary", ""),
        )
    }

    /** A notification is only useful when the user is not already looking at the app. */
    fun shouldNotify(card: CardInfo?, appVisible: Boolean): Boolean = card != null && !appVisible
}
