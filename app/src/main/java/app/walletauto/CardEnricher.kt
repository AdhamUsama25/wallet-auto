package app.walletauto

import app.walletauto.data.AccountMapping
import app.walletauto.data.CardField
import app.walletauto.data.ReviewCard
import app.walletauto.data.WalletDao
import javax.inject.Inject

/** Fills in what the message itself does not say. */
class CardEnricher @Inject constructor(private val dao: WalletDao) {
    /**
     * [card] with its account selected, unless the user edited the account by hand. Call it inside the
     * transaction that saves the card, or a link changed in between would be missed.
     */
    suspend fun enrich(card: ReviewCard, sender: String): ReviewCard {
        if (CardField.ACCOUNT in card.editedFields) return card
        val links = card.last4?.let { dao.linksOf(it) }.orEmpty()
        return card.copy(accountId = selectAccount(links, sender) { dao.defaultAccount(sender) })
    }

    /**
     * The way to make any change that can select another account: to a link, or to a sender's default
     * account. Pending cards follow in the same transaction. If [change] fails, for example because the
     * number is already linked for that sender, nothing is changed.
     */
    suspend fun changeLinks(change: suspend WalletDao.() -> Unit) = dao.inTransaction { changeAndRecalculate(change) }

    /**
     * How many pending cards [changeLinks] would update. It makes the same change and rolls it back, so
     * the number cannot differ from what saving does.
     */
    suspend fun countAffected(change: suspend WalletDao.() -> Unit): Int {
        var affected = 0
        try {
            dao.inTransaction {
                affected = changeAndRecalculate(change)
                throw RollBack()
            }
        } catch (_: RollBack) {
        }
        return affected
    }

    /** Returns how many cards it updated. */
    private suspend fun changeAndRecalculate(change: suspend WalletDao.() -> Unit): Int {
        dao.change()
        return dao.pendingCardsWithSender().count { (card, sender) ->
            val enriched = enrich(card, sender)
            (enriched != card).also { if (it) dao.update(enriched) }
        }
    }

    private class RollBack : Exception()
}

/**
 * MAP-2 and MAP-3. [links] are all those with the card's digits, whatever their sender. Null when they
 * lead to more than one account: the default account would then be a guess, so it is not tried.
 */
internal inline fun selectAccount(links: List<AccountMapping>, sender: String, defaultAccount: () -> String?): String? {
    links.find { it.sender == sender }?.let { return it.accountId }
    if (links.isEmpty()) return defaultAccount()
    return links.map { it.accountId }.distinct().singleOrNull()
}
