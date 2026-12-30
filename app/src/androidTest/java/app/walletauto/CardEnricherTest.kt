package app.walletauto

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
import app.walletauto.data.CardFee
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.MappingKind
import app.walletauto.data.Rule
import app.walletauto.data.RuleOperator
import app.walletauto.data.Sender
import app.walletauto.data.TransactionType
import app.walletauto.data.WalletCacheItem
import app.walletauto.data.WalletDao
import app.walletauto.data.WalletDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val NAME = "enricher-test.db"
private const val SENT = 1_798_000_000_000

@RunWith(AndroidJUnit4::class)
class CardEnricherTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: WalletDatabase
    private lateinit var enricher: CardEnricher
    private lateinit var messages: MessageIngest
    private var sent = SENT

    @Before
    fun open() {
        context.deleteDatabase(NAME)
        db = WalletDatabase.open(context, NAME)
        enricher = CardEnricher(db.dao())
        val parser = SmsParser.open(context)
        messages = MessageIngest(db.dao(), enricher) { parser }
        runBlocking { db.dao().insert(Sender("CIB", defaultAccountId = "default")) }
    }

    @After
    fun close() {
        db.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun aNewCardGetsItsAccountInTheOrderOfTheRules() {
        assertEquals("default", account(atm("1111")))
        assertEquals("a message without a number", "default", account(ingest("New kind of message, EGP 500.00")))

        link("1111", "any")
        assertEquals("any", account(atm("1111")))
        link("1111", "own", sender = "CIB")
        assertEquals("own", account(atm("1111")))

        link("2222", "any")
        link("2222", "other", sender = "NBE")
        assertNull("two accounts, so not even the default", account(atm("2222")))
    }

    /** T21 */
    @Test
    fun movingALinkUpdatesPendingAndNewCardsOnly() {
        val card = link("3333", "main", MappingKind.DEBIT_CARD)
        link("1111", "main", MappingKind.ACCOUNT_NUMBER)
        val byCard = atm("3333")
        val byNumber = transfer("1111")
        assertEquals(listOf("main", "main"), listOf(byCard, byNumber).map(::account))
        val chosen = atm("3333")
        val removed = atm("3333")
        val accepted = atm("3333")
        runBlocking {
            db.dao().editPendingCard(chosen) { CardDraft(account = "mine").applyTo(it) }
            db.dao().editPendingCard(removed) { CardDraft(account = "").applyTo(it) }
            db.dao().editPendingCard(byCard) { CardDraft(note = "kept").applyTo(it) }
            db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) }
        }

        change { update(card.copy(accountId = "moved")) }
        assertEquals(
            listOf("moved", "main", "mine", null, "main", "moved"),
            listOf(byCard, byNumber, chosen, removed, accepted, atm("3333")).map(::account),
        )
        val kept = card(byCard)
        assertEquals("kept" to setOf(CardField.NOTE), kept.note to kept.editedFields)

        // The number no longer has a link, so the default account is next.
        change { update(card.copy(digits = "9999")) }
        assertEquals("default", account(byCard))
    }

    @Test
    fun aLinkThatMakesTheNumberAmbiguousClearsTheAccount() {
        link("1111", "any")
        val id = atm("1111")
        assertEquals("any", account(id))
        link("1111", "other", sender = "NBE")
        assertNull(account(id))
    }

    @Test
    fun aRefusedLinkChangesNothing() {
        for ((digits, sender) in listOf("1111" to "CIB", "2222" to "")) {
            val first = link(digits, "main", sender = sender)
            val moving = link("9$digits", "second", sender = sender)
            val id = atm(digits)
            assertThrows(SQLiteConstraintException::class.java) { link(digits, "second", MappingKind.CREDIT_CARD, sender) }
            assertThrows(SQLiteConstraintException::class.java) {
                change {
                    update(first.copy(accountId = "second"))
                    update(moving.copy(digits = digits))
                }
            }
            assertEquals("main", account(id))
            assertEquals(listOf(first), runBlocking { db.dao().linksOf(digits) })
        }
    }

    @Test
    fun countingGivesTheNumberOfCardsThatSavingChangesAndSavesNothing() {
        val link = link("1111", "main")
        val cards = listOf(atm("1111"), atm("1111"), atm("2222"))
        val byHand = atm("1111")
        runBlocking { db.dao().editPendingCard(byHand) { CardDraft(account = "mine").applyTo(it) } }

        fun dump() = runBlocking {
            Triple(db.dao().pendingCards().first(), db.dao().links().first(), db.dao().senders().first())
        }
        val changes: List<suspend WalletDao.() -> Unit> = listOf(
            { update(link.copy(label = "Card")) },
            { update(link.copy(accountId = "moved")) },
            { insert(AccountMapping(kind = MappingKind.DEBIT_CARD, digits = "2222", accountId = "second")) },
            { setDefaultAccount("CIB", "new default") },
            { delete(link) },
            { setDefaultAccount("CIB", null) },
        )
        val counts = changes.map { change ->
            val before = dump()
            val count = runBlocking { enricher.countAffected(change) }
            assertEquals("counting saved something", before, dump())
            change(change)
            val changed = before.first.zip(dump().first).count { (old, new) -> old != new }
            assertEquals(changed, count)
            count
        }
        assertEquals(listOf(0, 2, 1, 0, 2, 2), counts)
        assertEquals(listOf(null, null, "second", "mine"), (cards + byHand).map(::account))
    }

    /** The count is made again whenever the pending cards change, so waking them up would never end. */
    @Test
    fun countingDoesNotReportAChangeOfTheCards() = runBlocking {
        atm("1111")
        val reports = Channel<Unit>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.IO) { db.dao().pendingCards().collect { reports.send(Unit) } }
        reports.receive()
        assertEquals(1, enricher.countAffected { setDefaultAccount("CIB", null) })
        assertNull(withTimeoutOrNull(1_000) { reports.receive() })
        enricher.changeAndRecalculate { setDefaultAccount("CIB", null) }
        withTimeout(5_000) { reports.receive() }
        watching.cancel()
    }

    @Test
    fun countingARefusedLinkThrowsLikeSavingIt() {
        link("1111", "main")
        val again = AccountMapping(kind = MappingKind.CREDIT_CARD, digits = "1111", accountId = "second")
        assertThrows(SQLiteConstraintException::class.java) { runBlocking { enricher.countAffected { insert(again) } } }
    }

    /** Whichever comes first, the card ends with the account of the link. */
    @Test
    fun aLinkMadeWhileACardArrivesIsNotMissed() {
        repeat(30) { round ->
            val digits = "%04d".format(round)
            runBlocking {
                launch(Dispatchers.IO) { atm(digits) }
                launch(Dispatchers.IO) { link(digits, "a$round") }
            }
        }
        val cards = runBlocking { db.dao().pendingCards().first() }.map { it.card }
        assertEquals(30, cards.size)
        for (card in cards) assertEquals("a${card.last4!!.toInt()}", card.accountId)
    }

    /** T1, T16 and T20 */
    @Test
    fun aPurchaseAndItsRefundArriveWithTheAccountAndEverythingFromTheRules() {
        link("2222", "credit", MappingKind.CREDIT_CARD)
        link("3333", "debit")
        rule("sample store", category = "shopping", labels = setOf("l1"), note = "{merchant} {amount} ({last4}) {ref}")
        rule("sample", labels = setOf("l2"))
        val purchase = "Your credit card ending with#2222 was charged for EGP 199.00 at PAYMOBS Sample Store on 26/12/26  at 21:30. " +
            "Card available limit is EGP  10000.00. For more details, please visit https://cib.eg/mb"
        val creditRefund = "The transaction on your credit card#2222  from PAYMOBS Sample Store  with EGP 80.00 on 20/11/26  at 20:49 " +
            "has been refunded. Please try again. Thank you"
        val debitRefund = "تم اضافة المعاملة من Sample Store بقيمة 15.00 EGP إلى بطاقتك المنتهية بـ **3333 . الرصيد المتاح EGP 515.00"
        val cards = listOf(purchase, creditRefund, debitRefund).map { card(ingest(it)) }
        assertEquals(listOf(-19900L, 8000L, 1500L), cards.map { it.amountMinor })
        assertEquals(listOf("credit", "credit", "debit"), cards.map { it.accountId })
        for (card in cards) assertEquals("shopping" to setOf("l1", "l2"), card.categoryId to card.labelIds)
        assertEquals(
            listOf("PAYMOBS Sample Store 199.00 (2222)", "PAYMOBS Sample Store 80.00 (2222)", "Sample Store 15.00 (3333)"),
            cards.map { it.note },
        )
    }

    @Test
    fun aRuleOnTheTypeAloneAppliesToATransferWithoutAName() {
        change {
            addRule(Rule(order = 0, transactionType = TransactionType.IPN_OUT, categoryId = "transfers", noteTemplate = "To {merchant} {ref}"))
        }
        val out = card(transfer("1111"))
        assertEquals(listOf(null, "transfers", "To a1b2c3d4"), listOf(out.merchant, out.categoryId, out.note))
        assertNull(card(atm("3333")).categoryId)
    }

    @Test
    fun changingRulesUpdatesOnlyPendingCardsAndOnlyWhatWasNotEdited() {
        val first = rule("cairo", category = "c1", labels = setOf("l1"), note = "n1")
        rule("sample", category = "c2", labels = setOf("l2"), note = "n2")
        val (free, chosen, removed, accepted) = List(4) { atm("3333") }
        runBlocking {
            db.dao().editPendingCard(chosen) { CardDraft(category = "mine").applyTo(it) }
            db.dao().editPendingCard(removed) { CardDraft(category = "", labels = emptySet(), note = "").applyTo(it) }
            db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) }
        }
        fun values() = listOf(free, chosen, removed, accepted)
            .map { id -> card(id).run { listOf(categoryId, labelIds.sorted().joinToString("+"), note) } }
        val gone = listOf(null, "", null)
        val before = listOf("c1", "l1+l2", "n1")
        assertEquals(listOf(before, listOf("mine", "l1+l2", "n1"), gone, before), values())

        change { moveRule(first.id, up = false) }
        assertEquals(listOf(listOf("c2", "l1+l2", "n2"), listOf("mine", "l1+l2", "n2"), gone, before), values())
        change { enableRule(rulesNow()[0].id, false) }
        assertEquals(listOf(listOf("c1", "l1", "n1"), listOf("mine", "l1", "n1"), gone, before), values())
        change { update(rulesNow()[1].copy(pattern = "no such name")) }
        assertEquals(listOf(gone, listOf("mine", "", null), gone, before), values())
        change { update(rulesNow()[1].copy(pattern = "atm")) }
        change { delete(rulesNow()[1]) }
        assertEquals(listOf(gone, listOf("mine", "", null), gone, before), values())
    }

    @Test
    fun rulesMoveDespiteTheUniqueOrder() {
        val ids = listOf("a", "b", "c").map { rule(it, category = it).id }
        fun order() = rules().joinToString("") { it.pattern!! }
        change { moveRule(ids[2], up = true) }
        assertEquals("acb", order())
        change { moveRule(ids[2], up = true) }
        assertEquals("cab", order())
        change { moveRule(ids[2], up = true) } // already the first
        change { moveRule(ids[1], up = false) } // already the last
        change { moveRule(99, up = false) } // deleted meanwhile
        assertEquals("cab", order())
        change { moveRule(ids[2], up = false) }
        assertEquals("acb", order())
        change { delete(rulesNow()[1]) }
        change { moveRule(ids[0], up = false) }
        assertEquals("ba", order())
        rule("d", category = "d")
        assertEquals("bad", order())
    }

    @Test
    fun whatWalletDeletedIsSkippedAndTheNextRuleCounts() {
        rule("sample", category = "deleted", labels = setOf("l1", "deleted"), note = "n")
        rule("sample", category = "food")
        fun wallet(vararg items: WalletCacheItem) = runBlocking { db.dao().replaceWalletCache(items.toList()) }
        assertEquals("a copy never loaded says nothing", "deleted", card(atm("3333")).categoryId)
        wallet(WalletCacheItem(CacheKind.CATEGORY, "food", "Food"), WalletCacheItem(CacheKind.LABEL, "l1", "One"))
        assertEquals(listOf("food", setOf("l1"), "n"), card(atm("3333")).run { listOf(categoryId, labelIds, note) })
    }

    /** T3, T6, T15, T17 and T18, for the fee only. */
    @Test
    fun onlyAnOutgoingTransferArrivesWithAFee() {
        assertEquals(CardFee(1, 1, enabled = true, amountMinor = 125), fee(transfer("1111")))
        assertEquals(50L, fee(transfer("1111", "20.00"))?.amountMinor)
        val others = listOf(
            "يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 3000.00 جم إلى حسابك المنتهي بـ ********1111 من TEST SENDER NAME " +
                "برقم مرجعي e5f6a7b8 بتاريخ 27-12-2026 10:15 للمزيد، برجاء الاتصال بـ 19666" to TransactionType.IPN_IN,
            "تم خصم مبلغ  EGP 60.00 من بطاقة الخصم المباشر المنتهية بـ **3333 عند SAMPLE GROCERY في 18/12/26 18:34 ، " +
                "الرصيد المتاح 500.00 EGP" to TransactionType.DEBIT_PURCHASE,
            "New kind of message, EGP 500.00" to TransactionType.NOT_UNDERSTOOD,
        ).map { (text, type) -> ingest(text) to type } + (atm("3333") to TransactionType.ATM)
        for ((id, type) in others) assertEquals(type to null, card(id).type to fee(id))
    }

    /** The second half is T4. */
    @Test
    fun anEditOfTheAmountRecalculatesTheFeeUnlessItWasSetByHand() {
        change {
            addRule(Rule(order = 0, transactionType = TransactionType.IPN_OUT, categoryId = "c", noteTemplate = "{amount}"))
        }
        val id = transfer("1111")
        edit(id, CardDraft(amount = "3000"))
        assertEquals(listOf(300L, "3000.00", "c"), listOf(fee(id)?.amountMinor, card(id).note, card(id).categoryId))
        edit(id, CardDraft(note = "mine"))
        edit(id, CardDraft(amount = "4000"))
        assertEquals(400L to "mine", fee(id)?.amountMinor to card(id).note)

        val byHand = CardFee(id, 1, enabled = true, amountMinor = 200, isManual = true)
        runBlocking { db.dao().save(byHand) }
        edit(id, CardDraft(amount = "50000"))
        edit(id, CardDraft(type = TransactionType.ATM))
        change { update(feeTypesNow()[0].copy(minMinor = 1_000)) }
        assertEquals(-5_000_000L to byHand, card(id).amountMinor to fee(id))
    }

    @Test
    fun aNewTypeTurnsTheFeeOffAndOnAgain() {
        val id = transfer("1111")
        edit(id, CardDraft(type = TransactionType.IPN_IN))
        assertNull(fee(id))
        edit(id, CardDraft(type = TransactionType.IPN_OUT))
        assertEquals(125L, fee(id)?.amountMinor)
        runBlocking { db.dao().editPendingCard(id) { it.copy(status = CardStatus.QUEUED) } }
        assertEquals(false, runBlocking { enricher.edit(id, edit = CardDraft(amount = "9")::applyTo) })
        assertEquals(125L, fee(id)?.amountMinor)
    }

    @Test
    fun aChangedFeeTypeUpdatesPendingCardsAndADisabledOneIsNeverUsed() {
        val pending = transfer("1111")
        val accepted = transfer("1111")
        atm("3333")
        runBlocking { db.dao().editPendingCard(accepted) { it.copy(status = CardStatus.QUEUED) } }
        val instaPay = runBlocking { db.dao().feeTypesNow() }[0]
        assertEquals(1, runBlocking { enricher.countAffected { update(instaPay.copy(minMinor = 700)) } })
        assertEquals("counting saves nothing", 125L, fee(pending)?.amountMinor)
        change { update(instaPay.copy(minMinor = 700)) }
        assertEquals(listOf(700L, 125L), listOf(pending, accepted).map { fee(it)?.amountMinor })

        change { update(instaPay.copy(enabled = false)) }
        assertEquals(listOf(null, 125L), listOf(pending, accepted).map { fee(it)?.amountMinor })
        edit(pending, CardDraft(amount = "3000"))
        assertEquals(listOf(null, null), listOf(pending, transfer("1111")).map(::fee))
    }

    @Test
    fun aFeeTypePickedByHandFollowsTheAmountUntilAValueIsTyped() {
        val id = atm("3333")
        val size = card(id).amountMinor!!
        edit(id, CardDraft(fee = FeeDraft(true, 1)))
        assertEquals(setOf(CardField.FEE), card(id).editedFields)
        assertEquals(CardFee(id, 1, enabled = true, amountMinor = maxOf(50, -size / 1000)), fee(id))
        edit(id, CardDraft(amount = "3000"))
        assertEquals(300L, fee(id)?.amountMinor)
        change { update(feeTypesNow()[0].copy(minMinor = 700)) }
        assertEquals(700L, fee(id)?.amountMinor)
        edit(id, CardDraft(amount = "4000", fee = FeeDraft(true, 2, "5.00")))
        edit(id, CardDraft(amount = "9000"))
        assertEquals(CardFee(id, 2, enabled = true, amountMinor = 500, isManual = true), fee(id))
    }

    /** The row's key is the card, so there is never a second one. */
    @Test
    fun aFeeTurnedOffStaysOffAndComesBackInTheSameRow() {
        val id = transfer("1111")
        val auto = fee(id)
        edit(id, CardDraft(fee = auto.toDraft()))
        assertEquals("the same fee marks nothing", emptySet<CardField>(), card(id).editedFields)
        edit(id, CardDraft(fee = auto.toDraft().copy(on = false)))
        edit(id, CardDraft(amount = "3000"))
        change { update(feeTypesNow()[0].copy(minMinor = 60)) }
        assertEquals(CardFee(id, 1, enabled = false, isManual = true), fee(id))
        edit(id, CardDraft(fee = fee(id).toDraft().copy(on = true)))
        assertEquals(CardFee(id, 1, enabled = true, amountMinor = 300), fee(id))
        assertEquals(listOf(fee(id)), runBlocking { db.dao().pendingCards().first() }.map { it.fee })
    }

    private fun edit(id: Long, draft: CardDraft) =
        assertEquals(true, runBlocking { enricher.edit(id, draft.fee, draft::applyTo) })

    private fun fee(id: Long) = runBlocking { db.dao().fee(id) }

    private fun rule(
        name: String, category: String? = null, labels: Set<String> = emptySet(), note: String? = null,
    ): Rule {
        change {
            addRule(
                Rule(
                    order = 0, operator = RuleOperator.CONTAINS, pattern = name, categoryId = category, labelIds = labels,
                    noteTemplate = note,
                ),
            )
        }
        return rules().last()
    }

    private fun rules() = runBlocking { db.dao().rulesNow() }

    private fun atm(digits: String) =
        ingest("تم سحب مبلغ  EGP 1000.00  من بطاقة الخصم المباشر المنتهية بـ **$digits من SAMPLE ATM CAIRO " +
            "في 27/12/26 23:53 ، الرصيد المتاح EGP 400.00")

    /** Each with its own reference number except the first, or the later ones would be duplicates. */
    private fun transfer(digits: String, amount: String = "1250.00") =
        ingest("يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ $amount جم من حسابك المنتهي بـ ********$digits " +
            "برقم مرجعي ${if (sent == SENT) "a1b2c3d4" else "ref$sent"} بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666")

    private fun ingest(text: String): Long {
        val at = synchronized(this) { ++sent }
        return runBlocking { messages.ingest("CIB", text, at, at) }!!
    }

    private fun link(
        digits: String, account: String, kind: MappingKind = MappingKind.DEBIT_CARD, sender: String = "",
    ): AccountMapping {
        val link = AccountMapping(sender = sender, kind = kind, digits = digits, accountId = account)
        var id = 0L
        change { id = insert(link) }
        return link.copy(id = id)
    }

    private fun change(change: suspend WalletDao.() -> Unit) = runBlocking { enricher.changeAndRecalculate(change) }

    private fun card(id: Long) = runBlocking { db.dao().card(id)!! }
    private fun account(id: Long) = card(id).accountId
}
