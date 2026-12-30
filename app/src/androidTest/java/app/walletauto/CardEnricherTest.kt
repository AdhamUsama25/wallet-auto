package app.walletauto

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.walletauto.data.AccountMapping
import app.walletauto.data.CardField
import app.walletauto.data.CardStatus
import app.walletauto.data.MappingKind
import app.walletauto.data.Sender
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
        enricher.changeLinks { setDefaultAccount("CIB", null) }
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

    private fun change(change: suspend WalletDao.() -> Unit) = runBlocking { enricher.changeLinks(change) }

    private fun card(id: Long) = runBlocking { db.dao().card(id)!! }
    private fun account(id: Long) = card(id).accountId
}
