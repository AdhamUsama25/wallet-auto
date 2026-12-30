package app.walletauto

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.AccountMapping
import app.walletauto.data.CacheKind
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

    private fun transfer(digits: String) =
        ingest("يرجى العلم انه تم تنفيذ تحويل لحظي بمبلغ 1250.00 جم من حسابك المنتهي بـ ********$digits " +
            "برقم مرجعي a1b2c3d4 بتاريخ 28-12-2026 14:05 للمزيد، برجاء الاتصال بـ 19666")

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
