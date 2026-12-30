package app.walletauto

import app.walletauto.data.AccountMapping
import app.walletauto.data.CardField
import app.walletauto.data.CardWithSender
import app.walletauto.data.FeeType
import app.walletauto.data.ReviewCard
import app.walletauto.data.Rule
import app.walletauto.data.WalletDao
import javax.inject.Inject

/** Fills in what the message itself does not say. */
class CardEnricher @Inject constructor(private val dao: WalletDao) {
    /**
     * Gives a pending card its account, what the rules say and its fee, except for what the user edited by hand. Call
     * it inside the transaction that saves the card, or a link, rule or fee type changed in between would be missed.
     */
    suspend fun recalculate(cardId: Long) {
        recalculate(dao.pendingCardsWithSender().filter { it.card.id == cardId })
    }

    /**
     * [WalletDao.editPendingCard], with the user's choice of a fee, if any, and everything that depends on the edited
     * fields following in the same transaction.
     */
    suspend fun edit(cardId: Long, fee: FeeDraft? = null, edit: (ReviewCard) -> ReviewCard): Boolean {
        var saved = false
        dao.inTransaction {
            saved = dao.editPendingCard(cardId, edit)
            if (saved && fee != null) saveFee(cardId, fee)
            if (saved) recalculate(cardId)
        }
        return saved
    }

    /**
     * [edit] for a card that was accepted before. Links and rules made since then do not change it, only its fee follows.
     * [edit] is null if the transaction is in Wallet, and [editFee] false if the fee is. Only inside a transaction.
     */
    suspend fun editAccepted(cardId: Long, fee: FeeDraft?, editFee: Boolean, edit: ((ReviewCard) -> ReviewCard)?) {
        if (edit != null) dao.update(edit(dao.card(cardId)!!))
        if (!editFee) return
        if (fee != null) saveFee(cardId, fee)
        updateFee(dao.card(cardId)!!, dao.feeTypesNow())
    }

    /** Marks the fee as edited only if it ends up different from what the app makes of it. */
    private suspend fun saveFee(cardId: Long, draft: FeeDraft) {
        val card = dao.card(cardId) ?: return
        val types = dao.feeTypesNow()
        val old = dao.fee(cardId)
        val fee = draft.applyTo(card, types, old)
        if (fee == null || fee == feeOf(card, types, old)) return
        dao.save(fee)
        dao.update(card.copy(editedFields = card.editedFields + CardField.FEE))
    }

    private suspend fun enrich(card: ReviewCard, sender: String, rules: List<Rule>): ReviewCard {
        val withRules = applyRules(card, rules)
        if (CardField.ACCOUNT in card.editedFields) return withRules
        val links = card.last4?.let { dao.linksOf(it) }.orEmpty()
        return withRules.copy(accountId = selectAccount(links, sender) { dao.defaultAccount(sender) })
    }

    private suspend fun usableRules(): List<Rule> {
        val items = dao.walletItemsNow()
        return dao.rulesNow().map { it.withoutGone(items) }
    }

    /**
     * The way to make any change that [recalculate] depends on: to a link, a sender's default account, a
     * rule or a fee type. Pending cards follow in the same transaction. If [change] fails, for example because the
     * number is already linked for that sender, nothing is changed.
     */
    suspend fun changeAndRecalculate(change: suspend WalletDao.() -> Unit) = dao.inTransaction { apply(change) }

    /**
     * How many pending cards [changeAndRecalculate] would update. It makes the same change and rolls it back, so
     * the number cannot differ from what saving does.
     */
    suspend fun countAffected(change: suspend WalletDao.() -> Unit): Int {
        var affected = 0
        try {
            dao.inTransaction {
                affected = apply(change)
                throw RollBack()
            }
        } catch (_: RollBack) {
        }
        return affected
    }

    /** Returns how many cards it updated. */
    private suspend fun apply(change: suspend WalletDao.() -> Unit): Int {
        dao.change()
        return recalculate(dao.pendingCardsWithSender())
    }

    private suspend fun recalculate(cards: List<CardWithSender>): Int {
        val rules = usableRules()
        val feeTypes = dao.feeTypesNow()
        return cards.count { (card, sender) ->
            val enriched = enrich(card, sender, rules)
            if (enriched != card) dao.update(enriched)
            updateFee(enriched, feeTypes) || enriched != card
        }
    }

    /** Returns whether it changed. */
    private suspend fun updateFee(card: ReviewCard, types: List<FeeType>): Boolean {
        val old = dao.fee(card.id)
        val fee = feeOf(card, types, old)
        if (fee == old) return false
        if (fee == null) dao.deleteFee(card.id) else dao.save(fee)
        return true
    }
}

/** Thrown inside a transaction to undo it. */
internal class RollBack : Exception()

/**
 * MAP-2 and MAP-3. [links] are all those with the card's digits, whatever their sender. Null when they
 * lead to more than one account: the default account would then be a guess, so it is not tried.
 */
internal inline fun selectAccount(links: List<AccountMapping>, sender: String, defaultAccount: () -> String?): String? {
    links.find { it.sender == sender }?.let { return it.accountId }
    if (links.isEmpty()) return defaultAccount()
    return links.map { it.accountId }.distinct().singleOrNull()
}
