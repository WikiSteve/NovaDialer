package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class InboundSmsCoordinatorTest {

    private class FakeGate(
        var experiment: Boolean = true,
        roleAnswers: List<Boolean> = listOf(true)
    ) : SmsRoleGate {
        private val answers = ArrayDeque(roleAnswers)
        private var last = roleAnswers.lastOrNull() ?: true

        override fun experimentEnabled(): Boolean = experiment

        override fun isRoleOwner(): Boolean {
            if (answers.isNotEmpty()) last = answers.removeFirst()
            return last
        }
    }

    private class FakeStore(private val order: MutableList<String>) : SmsInboxStore {
        val deliveries = mutableSetOf<String>()
        val stored = mutableListOf<AssembledSms>()
        val insertedRowIds = mutableListOf<Long>()
        var failNext = false
        private var nextRowId = 1L

        override fun insertIfNew(message: AssembledSms): StoreResult {
            order.add("store:${message.deliveryId}")
            if (failNext) {
                failNext = false
                throw IOException("provider write failed")
            }
            if (!deliveries.add(message.deliveryId)) return StoreResult.Duplicate
            stored.add(message)
            val rowId = nextRowId++
            insertedRowIds.add(rowId)
            return StoreResult.Inserted(rowId)
        }
    }

    private class FakeContacts(var result: ContactLookup = ContactLookup.KNOWN) : ContactResolver {
        override fun lookup(address: String): ContactLookup = result
    }

    private class FakeNotifier(private val order: MutableList<String>) : SmsNotifier {
        var can = true
        val posted = mutableListOf<AssembledSms>()
        val postedRowIds = mutableListOf<Long>()
        val postedPairs = mutableListOf<Pair<AssembledSms, Long>>()

        override fun canAlert(): Boolean = can

        override fun post(message: AssembledSms, rowId: Long): Boolean {
            order.add("alert:${message.deliveryId}")
            posted.add(message)
            postedRowIds.add(rowId)
            postedPairs.add(message to rowId)
            return true
        }
    }

    private val order = mutableListOf<String>()
    private val store = FakeStore(order)
    private val contacts = FakeContacts()
    private val notifier = FakeNotifier(order)
    private var gate = FakeGate()

    private fun coordinator() = InboundSmsCoordinator(gate, store, contacts, notifier)

    private fun part(
        body: String = "hello",
        address: String = "15551234567",
        timestamp: Long = 1_000L,
        pdu: String = "pdu-$body"
    ) = InboundSmsPart(
        originatingAddress = address,
        displayOriginatingAddress = address,
        body = body,
        timestampMillis = timestamp,
        subscriptionId = 1,
        pduSha256 = pdu
    )

    @Test
    fun `experiment off touches neither store nor notifier`() {
        gate = FakeGate(experiment = false)
        val report = coordinator().deliver(listOf(part()))
        assertEquals(DeliverOutcome.DISABLED, report.outcome)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `role loss at entry touches neither store nor notifier`() {
        gate = FakeGate(roleAnswers = listOf(false))
        val report = coordinator().deliver(listOf(part()))
        assertEquals(DeliverOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `role loss before write suppresses the write and the notice`() {
        gate = FakeGate(roleAnswers = listOf(true, false))
        val report = coordinator().deliver(listOf(part()))
        assertEquals(DeliverOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `role loss before notice keeps the stored row but suppresses the notice`() {
        gate = FakeGate(roleAnswers = listOf(true, true, false))
        val report = coordinator().deliver(listOf(part()))
        assertEquals(DeliverOutcome.PROCESSED, report.outcome)
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertEquals(1, store.stored.size)
        assertTrue(notifier.posted.isEmpty())
        assertTrue(notifier.postedRowIds.isEmpty())
        assertTrue(notifier.postedPairs.isEmpty())
    }

    @Test
    fun `known contact alert carries the exact inserted row id`() {
        val report = coordinator().deliver(listOf(part()))
        assertEquals(1, report.alerted)
        assertEquals(store.insertedRowIds, notifier.postedRowIds)
        assertEquals(listOf(1L), notifier.postedRowIds)
        assertEquals(store.stored[0] to 1L, notifier.postedPairs[0])
    }

    @Test
    fun `two messages carry their own inserted row ids in order`() {
        coordinator().deliver(listOf(part("one", pdu = "pdu-one", timestamp = 1_000L)))
        coordinator().deliver(listOf(part("two", pdu = "pdu-two", timestamp = 1_001L)))
        assertEquals(listOf(1L, 2L), store.insertedRowIds)
        assertEquals(listOf(1L, 2L), notifier.postedRowIds)
        assertEquals(
            listOf(store.stored[0] to 1L, store.stored[1] to 2L),
            notifier.postedPairs
        )
    }

    @Test
    fun `storage happens before alert`() {
        coordinator().deliver(listOf(part()))
        assertEquals(2, order.size)
        assertTrue(order[0].startsWith("store:"))
        assertTrue(order[1].startsWith("alert:"))
    }

    @Test
    fun `provider write failure is an explicit failure and suppresses alert`() {
        store.failNext = true
        val report = coordinator().deliver(listOf(part()))
        assertEquals(DeliverOutcome.PERSIST_FAILED, report.outcome)
        assertEquals(1, report.storeFailures)
        assertEquals(0, report.stored)
        assertEquals(0, report.alerted)
        assertTrue(notifier.posted.isEmpty())
        assertTrue(notifier.postedRowIds.isEmpty())
        assertTrue(store.insertedRowIds.isEmpty())
    }

    @Test
    fun `duplicate delivery is not alerted again`() {
        val parts = listOf(part(pdu = "same-pdu"))
        coordinator().deliver(parts)
        val second = coordinator().deliver(parts)
        assertEquals(1, second.duplicates)
        assertEquals(0, second.alerted)
        assertEquals(1, store.stored.size)
        assertEquals(1, notifier.posted.size)
        assertEquals(listOf(1L), notifier.postedRowIds)
        assertEquals(listOf(1L), store.insertedRowIds)
    }

    @Test
    fun `unknown contact is stored silently`() {
        contacts.result = ContactLookup.UNKNOWN
        val report = coordinator().deliver(listOf(part()))
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `withheld sender is stored silently`() {
        contacts.result = ContactLookup.WITHHELD
        coordinator().deliver(listOf(part()))
        assertEquals(1, store.stored.size)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `contacts permission denial is stored silently`() {
        contacts.result = ContactLookup.PERMISSION_DENIED
        coordinator().deliver(listOf(part()))
        assertEquals(1, store.stored.size)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `contact provider error is stored silently`() {
        contacts.result = ContactLookup.PROVIDER_ERROR
        coordinator().deliver(listOf(part()))
        assertEquals(1, store.stored.size)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `notification permission denial suppresses alert but keeps storage`() {
        notifier.can = false
        val report = coordinator().deliver(listOf(part()))
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `multipart is stored as one aggregate inbox entry`() {
        val report = coordinator().deliver(
            listOf(part("Hello ", pdu = "p1"), part("world", pdu = "p2"))
        )
        assertEquals(1, report.stored)
        assertEquals(1, store.stored.size)
        assertEquals("Hello world", store.stored[0].body)
        assertEquals(2, store.stored[0].partCount)
    }

    @Test
    fun `two independent messages with equal bodies are both stored`() {
        coordinator().deliver(listOf(part("same", pdu = "pdu-a", timestamp = 1_000L)))
        coordinator().deliver(listOf(part("same", pdu = "pdu-b", timestamp = 1_001L)))
        assertEquals(2, store.stored.size)
        assertEquals(2, notifier.posted.size)
    }

    @Test
    fun `malformed delivery is an explicit failure not silent success`() {
        val report = coordinator().deliver(listOf(part()), malformed = 1)
        assertEquals(DeliverOutcome.MALFORMED, report.outcome)
        assertEquals(1, report.malformed)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `invalid aggregate is an explicit failure and persists nothing`() {
        val report = coordinator().deliver(listOf(part("a", address = "111"), part("b", address = "222")))
        assertEquals(DeliverOutcome.MALFORMED, report.outcome)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `empty part delivery is an explicit failure`() {
        val report = coordinator().deliver(emptyList())
        assertEquals(DeliverOutcome.MALFORMED, report.outcome)
        assertTrue(store.stored.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }
}
