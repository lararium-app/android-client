package app.lararium.hearth.watch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.lararium.MainActivity
import app.lararium.ui.approvals.ApprovalPresenter
import app.lararium.receiver.CardActionReceiver

/**
 * Manages notification channels and posts local notifications for custody cards,
 * assistant replies, and auth issues.
 */
object HearthNotifier {

    const val CHANNEL_CARDS = "hearth_cards"
    const val CHANNEL_REPLIES = "hearth_replies"

    const val GROUP_CARDS = "app.lararium.cards"
    const val GROUP_REPLIES = "app.lararium.replies"
    const val EXTRA_SESSION_ID = "lararium_session_id"

    /**
     * Lock-screen visibility for custody card notifications (issue #8).
     * Approval cards never render on a secured lock screen.
     */
    fun cardVisibility(): Int = NotificationCompat.VISIBILITY_SECRET

    /**
     * Text shown on a secured lock screen in place of a pending card (issue #164).
     * Deliberately generic: no tool name, arguments, destination or lane.
     */
    const val CARD_PUBLIC_TEXT = "Approval needed \u2014 open Lararium"

    /** Marks a notification as the still-pending card (vs. a confirmation or error). */
    const val EXTRA_PENDING_CARD = "lararium_pending_card"

    /**
     * Lock-screen visibility for a PENDING card (issue #164). SECRET hid the approval
     * entirely, so a locked, unattended phone let it expire unseen. PRIVATE shows only
     * [CARD_PUBLIC_TEXT] (via the public version) until the device is unlocked; the
     * Allow/Deny actions still require authentication. Confirmations and errors keep
     * [cardVisibility] (SECRET), since they name the lane.
     */
    fun pendingCardVisibility(): Int = NotificationCompat.VISIBILITY_PRIVATE

    const val REPLY_PUBLIC_TEXT = "Lararium: new message"

    /**
     * Lock-screen visibility for agent reply notifications (finding L-11).
     * Reply notifications use VISIBILITY_PRIVATE with a redacted public version
     * showing only "Lararium: new message" on secured lock screens.
     */
    fun replyVisibility(): Int = NotificationCompat.VISIBILITY_PRIVATE

    /**
     * Idempotently ensures the required notification channels exist on API 26+.
     */
    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val cardsChannel = NotificationChannel(
                CHANNEL_CARDS,
                "Approvals",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Lararium custody card approvals waiting for review"
            }
            val repliesChannel = NotificationChannel(
                CHANNEL_REPLIES,
                "Replies",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Lararium assistant replies"
            }
            nm.createNotificationChannel(cardsChannel)
            nm.createNotificationChannel(repliesChannel)
        }
    }

    /**
     * Posts a high-importance notification alerting the user to a pending custody card approval.
     */
    fun notifyCard(context: Context, card: CardInfo) {
        ensureChannels(context)
        // Display-only: shown in the confirmation notification, never used for matching.
        val lane = ApprovalPresenter.shortLabel(card)
        val contentText = ApprovalPresenter.present(card).summary

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("lararium_open", "approvals")
        }
        val notifId = WatchLogic.cardNotificationId(card.id)
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val allowOnceIntent = Intent(context, CardActionReceiver::class.java).apply {
            action = CardActionReceiver.ACTION_ALLOW_ONCE
            putExtra(CardActionReceiver.EXTRA_CARD_ID, card.id)
            putExtra(CardActionReceiver.EXTRA_ACTION, "allow_once")
            putExtra(CardActionReceiver.EXTRA_LANE, lane)
        }
        val allowOncePendingIntent = PendingIntent.getBroadcast(
            context,
            (card.id + ":once").hashCode(),
            allowOnceIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val denyIntent = Intent(context, CardActionReceiver::class.java).apply {
            action = CardActionReceiver.ACTION_DENY
            putExtra(CardActionReceiver.EXTRA_CARD_ID, card.id)
            putExtra(CardActionReceiver.EXTRA_ACTION, "deny")
            putExtra(CardActionReceiver.EXTRA_LANE, lane)
        }
        val denyPendingIntent = PendingIntent.getBroadcast(
            context,
            (card.id + ":deny").hashCode(),
            denyIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val allowOnceAction = NotificationCompat.Action.Builder(
            0,
            "Review",
            allowOncePendingIntent,
        ).setAuthenticationRequired(true).build()

        val denyAction = NotificationCompat.Action.Builder(
            0,
            "Deny",
            denyPendingIntent,
        ).setAuthenticationRequired(true).build()

        // What a secured lock screen shows instead of the card: no tool, arguments or
        // actions, only that something needs approval (issue #164).
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_CARDS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Lararium")
            .setContentText(CARD_PUBLIC_TEXT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val notification = NotificationCompat.Builder(context, CHANNEL_CARDS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Lararium needs your approval")
            .setContentText(contentText)
            .setGroup(GROUP_CARDS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // The same card can be posted by the live turn stream and by the background
            // poll; re-posting updates in place and must not alert twice.
            .setOnlyAlertOnce(true)
            // PRIVATE + public version: the lock screen shows only CARD_PUBLIC_TEXT.
            .setVisibility(pendingCardVisibility())
            .setPublicVersion(publicVersion)
            .addExtras(android.os.Bundle().apply { putBoolean(EXTRA_PENDING_CARD, true) })
            .addAction(allowOnceAction)
            .addAction(denyAction)
            .build()

        // Unlock gating: only Actions can require authentication (API 30+, applied
        // above); the public version above keeps the card's content off a secured
        // lock screen (issues #8, #164).

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    /**
     * Silently cancels a pending card notification (issue #169). Called when the card
     * resolves on any surface — the tray row, another device, or expiry — so a settled
     * card never keeps a tappable notification alive.
     */
    fun cancelCard(context: Context, cardId: String) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(WatchLogic.cardNotificationId(cardId))
        }
    }

    /**
     * Cancels the notification for [cardId] only while it is still the PENDING card.
     * A confirmation or error notification posted under the same id (the user already
     * answered from the notification) is left alone.
     */
    fun cancelPendingCard(context: Context, cardId: String) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val id = WatchLogic.cardNotificationId(cardId)
            val stillPending = nm.activeNotifications.any {
                it.id == id && it.notification.extras.getBoolean(EXTRA_PENDING_CARD, false)
            }
            if (stillPending) NotificationManagerCompat.from(context).cancel(id)
        }
    }

    /**
     * Cancels the pending card notification and posts a brief confirmation notification
     * ("Allowed once: <lane>" / "Denied: <lane>").
     */
    fun notifyCardConfirmation(
        context: Context,
        cardId: String,
        verdict: String,
        lane: String,
    ) {
        ensureChannels(context)
        val notifId = WatchLogic.cardNotificationId(cardId)
        NotificationManagerCompat.from(context).cancel(notifId)

        val confirmationText = WatchLogic.confirmationText(verdict, lane)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("lararium_open", "approvals")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_CARDS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Approval recorded")
            .setContentText(confirmationText)
            .setGroup(GROUP_CARDS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Approval cards never render on a secured lock screen (issue #8).
            .setVisibility(cardVisibility())
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    /**
     * Cancels the pending card notification and surfaces a failure notification
     * directing the user to open the app.
     */
    fun notifyCardError(
        context: Context,
        cardId: String,
        failureReason: String? = null,
    ) {
        ensureChannels(context)
        val notifId = WatchLogic.cardNotificationId(cardId)
        NotificationManagerCompat.from(context).cancel(notifId)

        val rawText = if (!failureReason.isNullOrBlank()) {
            "Could not resolve — open app ($failureReason)"
        } else {
            "Could not resolve — open app"
        }
        val contentText = WatchLogic.truncate(rawText, 120)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("lararium_open", "approvals")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_CARDS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Lararium: could not resolve")
            .setContentText(contentText)
            .setGroup(GROUP_CARDS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Approval cards never render on a secured lock screen (issue #8).
            .setVisibility(cardVisibility())
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    /**
     * Posts a notification for an assistant reply with session ID for stable notification deduplication.
     */
    fun notifyReply(
        context: Context,
        sessionId: String,
        sessionTitle: String,
        reply: ReplyPreview,
    ) {
        ensureChannels(context)
        val title = if (sessionTitle.isNotBlank()) {
            "Lararium: ${WatchLogic.truncate(sessionTitle, 40)}"
        } else {
            "Lararium: new reply"
        }
        val contentText = WatchLogic.truncate(reply.text)

        val notifId = (sessionId + reply.seq).hashCode()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SESSION_ID, sessionId)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val publicNotification = NotificationCompat.Builder(context, CHANNEL_REPLIES)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Lararium")
            .setContentText(REPLY_PUBLIC_TEXT)
            .build()

        val notification = NotificationCompat.Builder(context, CHANNEL_REPLIES)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(contentText)
            .setGroup(GROUP_REPLIES)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(replyVisibility())
            .setPublicVersion(publicNotification)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }

    /**
     * Posts a rate-limited notification when the user's hearth rejects the auth token.
     */
    fun notifyAuthError(context: Context) {
        ensureChannels(context)
        val notifId = "hearth_auth_error".hashCode()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_REPLIES)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Lararium: pairing rejected")
            .setContentText("Your hearth refused this token. Re-pair from the terminal.")
            .setGroup(GROUP_REPLIES)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }
}



