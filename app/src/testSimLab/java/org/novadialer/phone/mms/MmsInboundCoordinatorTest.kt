package org.novadialer.phone.mms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.novadialer.phone.sms.ActiveSubscription
import org.novadialer.phone.sms.ContactLookup
import org.novadialer.phone.sms.ContactResolver
import org.novadialer.phone.sms.NO_SUBSCRIPTION_ID
import java.io.IOException

class MmsInboundCoordinatorTest {

    private class FakeGate(
        var experiment: Boolean = true,
        var mmsLab: Boolean = true,
        roleAnswers: List<Boolean> = listOf(true)
    ) : MmsRoleGate {
        private val answers = ArrayDeque(roleAnswers)
        private var last = roleAnswers.lastOrNull() ?: true

        override fun experimentEnabled(): Boolean = experiment

        override fun mmsLabEnabled(): Boolean = mmsLab

        override fun isRoleOwner(): Boolean {
            if (answers.isNotEmpty()) last = answers.removeFirst()
            return last
        }
    }

    private class FakeConfig(
        var mmsc: String? = "http://10.0.2.2:8080/mmsc",
        var network: Boolean = true,
        var max: Long = 128 * 1024
    ) : MmsConfigSource {
        override fun mmscFor(subscriptionId: Int): String? = mmsc
        override fun hasMmsNetwork(subscriptionId: Int): Boolean = network
        override fun maxMessageSize(subscriptionId: Int): Long = max
    }

    private class FakeDownloader(
        var result: MmsFetchResult,
        private val calls: MutableList<Triple<String, Int, Long>> = mutableListOf()
    ) : MmsDownloader {
        val requests: List<Triple<String, Int, Long>> get() = calls

        override fun download(location: String, subscriptionId: Int, maxBytes: Long): MmsFetchResult {
            calls.add(Triple(location, subscriptionId, maxBytes))
            return result
        }
    }

    private class FakeLedger : MmsLedger {
        val rows = LinkedHashMap<String, MmsLedgerRow>()
        val failures = LinkedHashMap<String, String>()
        var reserveCalls = 0
        var commitCalls = 0

        override fun reserve(identity: String): MmsReservation {
            reserveCalls++
            val existing = rows[identity]
            if (existing == null) {
                val row = MmsLedgerRow(identity, MmsLedgerState.RESERVED)
                rows[identity] = row
                return MmsReservation.Reserved(row)
            }
            return when (existing.state) {
                MmsLedgerState.COMMITTED -> MmsReservation.Duplicate(existing)
                MmsLedgerState.RESERVED -> MmsReservation.InProgress(existing)
                MmsLedgerState.FAILED -> {
                    val row = existing.copy(state = MmsLedgerState.RESERVED)
                    rows[identity] = row
                    MmsReservation.Reserved(row)
                }
            }
        }

        override fun commit(identity: String, mmsRowId: Long, messageId: String?, threadId: Long?) {
            commitCalls++
            rows[identity] = MmsLedgerRow(identity, MmsLedgerState.COMMITTED, mmsRowId, messageId, threadId)
        }

        override fun markFailed(identity: String, cause: String) {
            failures[identity] = cause
            rows[identity] = (rows[identity] ?: MmsLedgerRow(identity, MmsLedgerState.FAILED))
                .copy(state = MmsLedgerState.FAILED)
        }

        override fun findByMessage(messageId: String, threadId: Long): MmsLedgerRow? =
            rows.values.firstOrNull { it.messageId == messageId && it.threadId == threadId }
    }

    private class FakeStore(private val order: MutableList<String>) : MmsProviderStore {
        val messages = mutableListOf<MmsRow>()
        val parts = LinkedHashMap<Long, MutableList<MmsPart>>()
        val addresses = LinkedHashMap<Long, MutableList<MmsAddress>>()
        val deleted = mutableListOf<Long>()
        var failMessage = false
        var messageRowIdOverride: Long? = null
        var failPart = false
        var failAddress = false
        var verifyResult = true
        var orphan: Long? = null
        var threadId = 42L
        var threadFailure: Exception? = null

        override fun threadIdFor(address: String): Long {
            threadFailure?.let { throw it }
            return threadId
        }

        override fun findOrphan(
            messageId: String?,
            dateMillis: Long,
            threadId: Long,
            subscriptionId: Int
        ): Long? = orphan

        override fun insertMessage(row: MmsRow): Long {
            order.add("store")
            if (failMessage) throw IOException("mms insert failed")
            messages.add(row)
            messageRowIdOverride?.let { return it }
            val rowId = 100L + messages.size
            parts[rowId] = mutableListOf()
            addresses[rowId] = mutableListOf()
            return rowId
        }

        override fun insertPart(mmsRowId: Long, part: MmsPart): Long {
            if (failPart) throw IOException("part insert failed")
            parts.getValue(mmsRowId).add(part)
            return parts.getValue(mmsRowId).size.toLong()
        }

        override fun insertAddress(mmsRowId: Long, address: MmsAddress): Long {
            if (failAddress) throw IOException("addr insert failed")
            addresses.getValue(mmsRowId).add(address)
            return addresses.getValue(mmsRowId).size.toLong()
        }

        override fun verify(mmsRowId: Long, expected: List<MmsPart>): Boolean = verifyResult

        override fun deleteMessage(mmsRowId: Long) {
            deleted.add(mmsRowId)
        }
    }

    private class FakeContacts(var result: ContactLookup = ContactLookup.KNOWN) : ContactResolver {
        override fun lookup(address: String): ContactLookup = result
    }

    private class FakeNotifier(
        private val order: MutableList<String>,
        var can: Boolean = true,
        var postResult: Boolean = true
    ) : MmsNotifier {
        val posted = mutableListOf<StoredMms>()

        override fun canAlert(): Boolean = can

        override fun post(message: StoredMms): Boolean {
            order.add("alert")
            if (!postResult) return false
            posted.add(message)
            return true
        }
    }

    private fun sub(id: Int) = ActiveSubscription(id, 0, "Carrier $id", "SIM $id")

    private val order = mutableListOf<String>()
    private val store = FakeStore(order)
    private val ledger = FakeLedger()
    private val contacts = FakeContacts()
    private val notifier = FakeNotifier(order)
    private val config = FakeConfig()
    private val retrieveBytes = MmsPduFixtures.retrieve()
    private val downloader = FakeDownloader(MmsFetchResult.Fetched(retrieveBytes))
    private var gate = FakeGate()
    private var activeSubscriptions = listOf(sub(1))

    private fun coordinator() = MmsInboundCoordinator(
        roleGate = gate,
        subscriptions = { activeSubscriptions },
        config = config,
        pushParser = WapMmsPduParser(),
        downloader = downloader,
        retrieveParser = WapMmsPduParser(),
        ledger = ledger,
        store = store,
        contacts = contacts,
        notifier = notifier,
        clock = { 1_700_000_000_000L }
    )

    private fun push(transactionId: String = "N1-1") =
        MmsPduFixtures.notification(transactionId = transactionId)

    private fun identityOf(transactionId: String = "N1-1"): String {
        val bytes = push(transactionId)
        return MmsIdentity.inbound(
            subscriptionId = 1,
            address = "+12025550101",
            messageId = "mms-fixture-1",
            transactionId = transactionId,
            contentLocation = "http://10.0.2.2:8080/retrieve/token-1",
            rawPushSha256 = MmsDigest.sha256(bytes)
        )
    }

    private fun assertNothingTouched() {
        assertTrue(downloader.requests.isEmpty())
        assertEquals(0, ledger.reserveCalls)
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    // ------------------------------------------------------------------ gates

    @Test
    fun `experiment off touches nothing`() {
        gate = FakeGate(experiment = false)
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.DISABLED, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `mms lab off touches nothing`() {
        gate = FakeGate(mmsLab = false)
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.DISABLED, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `role loss at entry touches nothing`() {
        gate = FakeGate(roleAnswers = listOf(false))
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.NOT_ROLE_OWNER, report.outcome)
        assertNothingTouched()
    }

    // ----------------------------------------------------------------- parsing

    @Test
    fun `malformed push is explicit and writes nothing`() {
        val report = coordinator().onWapPush(byteArrayOf(1, 2, 3), 1)
        assertEquals(MmsPushOutcome.MALFORMED_PUSH, report.outcome)
        assertNothingTouched()
    }

    // ------------------------------------------------------------ subscription

    @Test
    fun `missing push subscription is a hard stop`() {
        val report = coordinator().onWapPush(push(), NO_SUBSCRIPTION_ID)
        assertEquals(MmsPushOutcome.PENDING_NO_SUB, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `stale push subscription is a hard stop`() {
        val report = coordinator().onWapPush(push(), 9)
        assertEquals(MmsPushOutcome.PENDING_NO_SUB, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `no active subscription is a hard stop`() {
        activeSubscriptions = emptyList()
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PENDING_NO_SUB, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `no MMSC is a hard stop`() {
        config.mmsc = null
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PENDING_NO_MMSC, report.outcome)
        assertNothingTouched()
    }

    @Test
    fun `no MMS network is a hard stop`() {
        config.network = false
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PENDING_NO_NET, report.outcome)
        assertNothingTouched()
    }

    // --------------------------------------------------------------- download

    @Test
    fun `download uses the explicit subscription and the push location`() {
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.NOTIFIED, report.outcome)
        assertEquals(
            Triple("http://10.0.2.2:8080/retrieve/token-1", 1, 128L * 1024),
            downloader.requests.single()
        )
    }

    @Test
    fun `download size is bounded by the retrieve cap`() {
        config.max = Long.MAX_VALUE
        coordinator().onWapPush(push(), 1)
        assertEquals(MMS_MAX_RETRIEVE_BYTES, downloader.requests.single().third)
    }

    @Test
    fun `download failure marks the identity failed and never stores or notifies`() {
        downloader.result = MmsFetchResult.Failed("offline")
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.DOWNLOAD_FAILED, report.outcome)
        assertTrue(ledger.failures.containsKey(identityOf()))
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `retryable download failure is reported as retryable`() {
        downloader.result = MmsFetchResult.Failed("timeout", retryable = true)
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.RETRYABLE, report.outcome)
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun `malformed retrieve never stores or notifies`() {
        downloader.result = MmsFetchResult.Fetched(byteArrayOf(1, 2, 3))
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.MALFORMED_RETRIEVE, report.outcome)
        assertTrue(ledger.failures.containsKey(identityOf()))
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `message id mismatch is rejected`() {
        downloader.result = MmsFetchResult.Fetched(MmsPduFixtures.retrieve(messageId = "other-id"))
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.MISMATCH, report.outcome)
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    // -------------------------------------------------------------- persistence

    @Test
    fun `successful download stores one mms row with ordered parts and addresses`() {
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.NOTIFIED, report.outcome)
        assertEquals(1, report.stored)
        assertEquals(1, report.alerted)
        assertEquals(1, store.messages.size)
        assertEquals(42L, store.messages.single().threadId)
        assertEquals(1, store.messages.single().subscriptionId)
        assertEquals(MMS_MESSAGE_BOX_INBOX, store.messages.single().messageBox)
        val parts = store.parts.values.single()
        assertEquals(listOf(0, 1), parts.map { it.seq })
        assertEquals("Example MMS fixture", parts[0].text)
        val addresses = store.addresses.values.single()
        assertEquals(MMS_ADDR_TYPE_FROM, addresses.first().type)
        assertEquals("+12025550101", addresses.first().address)
        assertEquals(MMS_ADDR_TYPE_TO, addresses[1].type)
        assertEquals(listOf("store", "alert"), order)
    }

    @Test
    fun `known contact alert carries the exact persisted mms row id`() {
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.NOTIFIED, report.outcome)
        assertEquals(101L, report.mmsRowId)
        assertEquals(listOf(101L), notifier.posted.map { it.mmsRowId })
        assertEquals(101L, ledger.rows[identityOf()]?.mmsRowId)
    }

    @Test
    fun `non-positive provider row id is a provider error and never notifies`() {
        for (badRowId in listOf(0L, -5L)) {
            val localOrder = mutableListOf<String>()
            val localStore = FakeStore(localOrder).apply { messageRowIdOverride = badRowId }
            val localLedger = FakeLedger()
            val localNotifier = FakeNotifier(localOrder)
            val report = MmsInboundCoordinator(
                roleGate = FakeGate(),
                subscriptions = { listOf(sub(1)) },
                config = FakeConfig(),
                pushParser = WapMmsPduParser(),
                downloader = FakeDownloader(MmsFetchResult.Fetched(retrieveBytes)),
                retrieveParser = WapMmsPduParser(),
                ledger = localLedger,
                store = localStore,
                contacts = FakeContacts(),
                notifier = localNotifier
            ).onWapPush(push(), 1)
            assertEquals("$badRowId must be a provider error", MmsPushOutcome.PROVIDER_ERROR, report.outcome)
            assertEquals(null, report.mmsRowId)
            assertEquals(0, report.alerted)
            assertTrue("$badRowId must not alert", localNotifier.posted.isEmpty())
            assertEquals(0, localLedger.commitCalls)
            assertTrue(localLedger.failures.containsKey(identityOf()))
            assertTrue(localStore.deleted.isEmpty())
        }
    }

    @Test
    fun `duplicate redelivery stores once and alerts once`() {
        val bytes = push()
        val first = coordinator().onWapPush(bytes, 1)
        val second = coordinator().onWapPush(bytes, 1)
        assertEquals(MmsPushOutcome.NOTIFIED, first.outcome)
        assertEquals(MmsPushOutcome.DUPLICATE, second.outcome)
        assertEquals(1, store.messages.size)
        assertEquals(1, notifier.posted.size)
        assertEquals(listOf(101L), notifier.posted.map { it.mmsRowId })
        assertEquals(1, ledger.commitCalls)
    }

    @Test
    fun `in progress identity is not downloaded again`() {
        ledger.rows[identityOf()] = MmsLedgerRow(identityOf(), MmsLedgerState.RESERVED)
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.IN_PROGRESS, report.outcome)
        assertTrue(downloader.requests.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `two independent equal body messages are both stored and alerted`() {
        coordinator().onWapPush(push("N1-1"), 1)
        coordinator().onWapPush(push("N1-2"), 1)
        assertEquals(2, store.messages.size)
        assertEquals(2, notifier.posted.size)
        assertEquals(listOf(101L, 102L), notifier.posted.map { it.mmsRowId })
    }

    @Test
    fun `provider insert failure is explicit and never notifies`() {
        store.failMessage = true
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PROVIDER_ERROR, report.outcome)
        assertTrue(store.deleted.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `part insert failure deletes the partial row`() {
        store.failPart = true
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PROVIDER_ERROR, report.outcome)
        assertEquals(listOf(101L), store.deleted)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `address insert failure deletes the partial row`() {
        store.failAddress = true
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PROVIDER_ERROR, report.outcome)
        assertEquals(1, store.deleted.size)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `verification failure deletes the row and never notifies`() {
        store.verifyResult = false
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PROVIDER_ERROR, report.outcome)
        assertEquals(null, report.mmsRowId)
        assertEquals(listOf(101L), store.deleted)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `orphan adoption avoids a second row`() {
        store.orphan = 77L
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.DUPLICATE, report.outcome)
        assertEquals(77L, report.mmsRowId)
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
        assertEquals(1, ledger.commitCalls)
    }

    @Test
    fun `thread lookup permission denial is explicit`() {
        store.threadFailure = SecurityException("denied")
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PERMISSION_DENIED, report.outcome)
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `thread lookup failure is a provider error`() {
        store.threadFailure = IOException("db")
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.PROVIDER_ERROR, report.outcome)
        assertTrue(store.messages.isEmpty())
    }

    // -------------------------------------------------------------- role order

    @Test
    fun `role loss before write suppresses the write`() {
        gate = FakeGate(roleAnswers = listOf(true, false))
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(store.messages.isEmpty())
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `role loss before notice keeps the row and suppresses the alert`() {
        gate = FakeGate(roleAnswers = listOf(true, true, false))
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.STORED, report.outcome)
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertEquals(1, store.messages.size)
        assertTrue(notifier.posted.isEmpty())
    }

    // ---------------------------------------------------------------- contacts

    @Test
    fun `unknown contact is stored silently`() {
        contacts.result = ContactLookup.UNKNOWN
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.STORED, report.outcome)
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertEquals(1, store.messages.size)
        assertTrue(notifier.posted.isEmpty())
    }

    @Test
    fun `withheld denied and provider error contacts are stored silently`() {
        for (lookup in listOf(
            ContactLookup.WITHHELD,
            ContactLookup.PERMISSION_DENIED,
            ContactLookup.PROVIDER_ERROR
        )) {
            val localOrder = mutableListOf<String>()
            val localStore = FakeStore(localOrder)
            val localNotifier = FakeNotifier(localOrder)
            val localContacts = FakeContacts(lookup)
            val report = MmsInboundCoordinator(
                roleGate = FakeGate(),
                subscriptions = { listOf(sub(1)) },
                config = FakeConfig(),
                pushParser = WapMmsPduParser(),
                downloader = FakeDownloader(MmsFetchResult.Fetched(retrieveBytes)),
                retrieveParser = WapMmsPduParser(),
                ledger = FakeLedger(),
                store = localStore,
                contacts = localContacts,
                notifier = localNotifier
            ).onWapPush(push(), 1)
            assertEquals("$lookup must be stored", MmsPushOutcome.STORED, report.outcome)
            assertEquals(1, localStore.messages.size)
            assertTrue("$lookup must not alert", localNotifier.posted.isEmpty())
        }
    }

    @Test
    fun `notification permission denial keeps storage`() {
        notifier.can = false
        val report = coordinator().onWapPush(push(), 1)
        assertEquals(MmsPushOutcome.STORED, report.outcome)
        assertEquals(1, report.stored)
        assertEquals(0, report.alerted)
        assertEquals(1, store.messages.size)
        assertTrue(notifier.posted.isEmpty())
    }
}
