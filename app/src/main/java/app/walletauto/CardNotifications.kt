package app.walletauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.BidiFormatter
import android.text.TextDirectionHeuristics
import android.util.Log
import app.walletauto.data.CardStatus
import app.walletauto.data.ReviewCard
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val CHANNEL = "new cards"
private const val GROUP = "new cards"
private const val CARD_ID = "cardId"
private const val OPEN_TOKEN = "openToken"

/** Card IDs start at 1, and each is also the ID of the card's notification. */
private const val SUMMARY = 0

/**
 * Android silently drops an app's notifications over a limit, 25 at the lowest. Cards leave the count a
 * moment after they are cancelled, so this leaves room for a full set of old ones, a full set of new
 * ones and the summary.
 */
private const val MOST_SHOWN = 12

/** One notification for each pending card, in one group. */
@Singleton
class CardNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: WalletDatabase,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Keeps [show] and [removeAnswered] from each acting on what the other is changing. */
    private val oneAtATime = Mutex()

    /**
     * Alerts once, however many [cardIds] there are. The cards are already saved, so a failure here is
     * only logged. Android ignores this if the user refused notifications.
     */
    suspend fun show(cardIds: List<Long>) = oneAtATime.withLock {
        val pending = cardIds.takeLast(MOST_SHOWN).mapNotNull { pendingCard(it) }
        if (pending.isEmpty()) return@withLock
        try {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.new_cards), NotificationManager.IMPORTANCE_HIGH),
            )
            val alert =
                if (pending.size == 1) Notification.GROUP_ALERT_CHILDREN else Notification.GROUP_ALERT_SUMMARY
            shownCards().sorted().dropLast(MOST_SHOWN - pending.size).forEach(manager::cancel)
            for (card in pending) manager.notify(card.id.toInt(), notification(card, alert))
            manager.notify(SUMMARY, summary(alert))
        } catch (e: RuntimeException) {
            Log.w("CardNotifications", "Could not notify", e)
        }
    }

    /**
     * Runs for as long as the app does. The only place that removes the notification of a card that was
     * deleted or is no longer pending, so whatever changes a card need not think of it.
     */
    suspend fun removeAnswered() {
        // Deleting a message deletes its card.
        db.invalidationTracker.createFlow("review_card", "sms_message").collect {
            oneAtATime.withLock {
                val (pending, answered) = shownCards().partition { pendingCard(it.toLong()) != null }
                answered.forEach(manager::cancel)
                if (answered.isNotEmpty() && pending.isEmpty()) manager.cancel(SUMMARY)
            }
        }
    }

    private suspend fun pendingCard(id: Long) = db.dao().card(id)?.takeIf { it.status == CardStatus.PENDING }

    /** By [GROUP], because Android may add a summary of its own. */
    private fun shownCards(): List<Int> =
        manager.activeNotifications.filter { it.notification.group == GROUP && it.id != SUMMARY }.map { it.id }

    private fun notification(card: ReviewCard, alert: Int): Notification {
        val type = context.getString(typeName(card.type))
        val builder = builder(alert, card.id).setWhen(card.occurredAt).setShowWhen(true)
        if (card.type == TransactionType.NOT_UNDERSTOOD) {
            builder.setContentTitle(type).setContentText(context.getString(R.string.notification_incomplete))
        } else {
            val bidi = BidiFormatter.getInstance()
            // Left to right, or Arabic moves the sign to the other end.
            val amount = card.amountMinor?.let { displayAmount(it, card.currency) }
            builder.setContentTitle(amount?.let { bidi.unicodeWrap(it, TextDirectionHeuristics.LTR) } ?: type)
                .setContentText(card.merchant?.let(bidi::unicodeWrap) ?: type)
        }
        return builder.setPublicVersion(withoutDetails(alert, card.id, R.string.notification_new_card)).build()
    }

    /** Private like the cards, because Android may add lines from them to it. */
    private fun summary(alert: Int): Notification = builder(alert)
        .setContentTitle(context.getString(R.string.new_cards))
        .setGroupSummary(true)
        .setPublicVersion(withoutDetails(alert, null, R.string.new_cards))
        .build()

    /** What a locked phone shows. */
    private fun withoutDetails(alert: Int, cardId: Long?, title: Int): Notification =
        builder(alert, cardId).setContentTitle(context.getString(title)).build()

    private fun builder(alert: Int, cardId: Long? = null) = Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_card)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setCategory(Notification.CATEGORY_STATUS)
        .setGroup(GROUP)
        .setGroupAlertBehavior(alert)
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                cardId?.toInt() ?: SUMMARY, // extras alone do not make two of these different
                openCardIntent(context, cardId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
}

/** Opens the app, or brings it forward as it is, and shows the card. */
internal fun openCardIntent(context: Context, cardId: Long?): Intent =
    openAppIntent(context).apply { if (cardId != null) putExtra(CARD_ID, cardId) }

/** The same, for the token screen. */
internal fun openTokenIntent(context: Context): Intent = openAppIntent(context).putExtra(OPEN_TOKEN, true)

private fun openAppIntent(context: Context) = Intent(context, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/** The card to show, or null. Opening the app from the recent apps repeats its old intent, which does not count. */
internal fun cardToShow(intent: Intent): Long? =
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) null
    else intent.getLongExtra(CARD_ID, 0).takeIf { it > 0 }

internal fun isForToken(intent: Intent): Boolean =
    intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 && intent.getBooleanExtra(OPEN_TOKEN, false)
