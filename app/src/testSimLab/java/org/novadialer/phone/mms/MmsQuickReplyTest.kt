package org.novadialer.phone.mms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.novadialer.phone.sms.ActiveSubscription
import org.novadialer.phone.sms.QuickReplyRoute
import org.novadialer.phone.sms.QuickReplyRouter
import org.novadialer.phone.sms.QuickReplyTransport
import org.novadialer.phone.sms.QuickReplyTransportResolver
import org.novadialer.phone.sms.RespondViaMessageRequest
import java.io.IOException

class MmsQuickReplyTest {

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

    private class FakeStore(private val order: MutableList<String>) : MmsOutgoingStore {
        val dispatched = mutableListOf<Long>()
        val sent = mutableListOf<Long>()
        val failed = mutableListOf<Pair<Long, Int>>()
        var failPersist = false

        override fun persistOutbox(message: OutgoingMms, timestampMillis: Long): Long {
            order.add("persist:${message.address}:${message.token}")
            if (failPersist) throw IOException("db write failed")
            return 9L
        }

        override fun markDispatched(rowId: Long) {
            order.add("dispatched:$rowId")
            dispatched.add(rowId)
        }

        override fun markSent(rowId: Long, messageId: String?) {
            order.add("sent:$rowId")
            sent.add(rowId)
        }

        override fun markFailed(rowId: Long, errorCode: Int) {
            order.add("failed:$rowId:$errorCode")
            failed.add(rowId to errorCode)
        }
    }

    private class FakeSender(private val order: MutableList<String>) : MmsTextSender {
        var result: MmsSendResult = MmsSendResult.Dispatched("token-1")
        var calls = 0

        override fun send(message: OutgoingMms, rowId: Long): MmsSendResult {
            order.add("send:${message.address}:${message.subscriptionId}")
            calls++
            return result
        }
    }

    private fun sub(id: Int) = ActiveSubscription(id, 0, "Carrier $id", "SIM $id")

    private fun request(
        scheme: String = "mms",
        address: String = "+15551234567",
        body: String = "quick reply",
        hint: Int? = null
    ) = RespondViaMessageRequest(
        recipientUri = "$scheme:$address",
        address = address,
        scheme = scheme,
        body = body,
        subscriptionHint = hint
    )

    // ------------------------------------------------------------- transport

    @Test
    fun `mms scheme is unsupported while the lab is off`() {
        assertEquals(
            QuickReplyTransport.UNSUPPORTED,
            QuickReplyTransportResolver.resolve("mms", "1")
        )
        assertTrue(
            QuickReplyRouter.route(
                request = request(),
                activeSubscriptions = listOf(sub(1)),
                sipEndpoints = emptyList()
            ) is QuickReplyRoute.Rejected
        )
    }

    @Test
    fun `mms scheme routes to MMS text only when enabled`() {
        assertEquals(
            QuickReplyTransport.MMS_TEXT,
            QuickReplyTransportResolver.resolve("mms", "1", mmsEnabled = true)
        )
        assertEquals(
            QuickReplyTransport.MMS_TEXT,
            QuickReplyTransportResolver.resolve("mmsto", "1", mmsEnabled = true)
        )
    }

    @Test
    fun `mms quick reply uses the explicit active subscription`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 2),
            activeSubscriptions = listOf(sub(1), sub(2)),
            sipEndpoints = emptyList(),
            mmsEnabled = true
        )
        assertTrue(route is QuickReplyRoute.MmsText)
        assertEquals(2, (route as QuickReplyRoute.MmsText).subscription.subscriptionId)
    }

    @Test
    fun `mms quick reply without a hint asks for a SIM`() {
        val route = QuickReplyRouter.route(
            request = request(hint = null),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList(),
            mmsEnabled = true
        )
        assertTrue(route is QuickReplyRoute.NeedsSimSelection)
    }

    @Test
    fun `mms quick reply with a stale hint asks for a SIM`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 9),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList(),
            mmsEnabled = true
        )
        assertTrue(route is QuickReplyRoute.NeedsSimSelection)
    }

    @Test
    fun `mms quick reply without active SIMs is rejected`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 1),
            activeSubscriptions = emptyList(),
            sipEndpoints = emptyList(),
            mmsEnabled = true
        )
        assertTrue(route is QuickReplyRoute.Rejected)
    }

    @Test
    fun `mms quick reply never routes to SIP`() {
        val route = QuickReplyRouter.route(
            request = request(address = "alice@pbx.local", hint = 1),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = listOf(org.novadialer.phone.sms.SipEndpoint("acc", "pbx.local")),
            mmsEnabled = true
        )
        assertTrue(route is QuickReplyRoute.MmsText)
    }

    // --------------------------------------------------------------- compose

    @Test
    fun `compose target parser accepts mms and mmsto`() {
        val mms = MmsComposeTargetParser.parse("mms:+15551234567?body=hello")
        assertEquals("+15551234567", mms?.address)
        assertEquals("hello", mms?.body)

        val mmsto = MmsComposeTargetParser.parse("mmsto:1234", bodyExtra = "from extra")
        assertEquals("1234", mmsto?.address)
        assertEquals("from extra", mmsto?.body)

        assertNull(MmsComposeTargetParser.parse("sms:1234"))
        assertNull(MmsComposeTargetParser.parse("mmsto:"))
        assertNull(MmsComposeTargetParser.parse(null))
        assertTrue(MmsComposeTargetParser.looksLikeMms("mmsto:1"))
        assertTrue(!MmsComposeTargetParser.looksLikeMms("smsto:1"))
    }

    // ------------------------------------------------------------ coordinator

    private val order = mutableListOf<String>()
    private val store = FakeStore(order)
    private val sender = FakeSender(order)
    private var gate = FakeGate()
    private var active = listOf(sub(1))

    private fun coordinator() = MmsQuickReplyCoordinator(
        roleGate = gate,
        activeSubscriptions = { active },
        store = store,
        sender = sender,
        clock = { 1_000L },
        tokenFactory = { "token-1" }
    )

    @Test
    fun `quick reply persists the outbox row before dispatch`() {
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.DISPATCHED, report.outcome)
        assertEquals(9L, report.rowId)
        assertEquals(
            listOf("persist:+15551234567:token-1", "send:+15551234567:1", "dispatched:9"),
            order
        )
    }

    @Test
    fun `quick reply experiment off persists nothing`() {
        gate = FakeGate(experiment = false)
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.DISABLED, report.outcome)
        assertTrue(order.isEmpty())
    }

    @Test
    fun `quick reply mms lab off persists nothing`() {
        gate = FakeGate(mmsLab = false)
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.DISABLED, report.outcome)
        assertTrue(order.isEmpty())
    }

    @Test
    fun `quick reply role loss at entry persists nothing`() {
        gate = FakeGate(roleAnswers = listOf(false))
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(order.isEmpty())
        assertEquals(0, sender.calls)
    }

    @Test
    fun `quick reply role loss after persist fails the row and skips dispatch`() {
        gate = FakeGate(roleAnswers = listOf(true, false))
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.NOT_ROLE_OWNER, report.outcome)
        assertEquals(0, sender.calls)
        assertEquals(listOf(9L to MmsQuickReplyCoordinator.ERROR_ROLE_LOST), store.failed)
    }

    @Test
    fun `quick reply dispatch failure marks the row failed`() {
        sender.result = MmsSendResult.Failed("no radio", errorCode = 7)
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.REJECTED, report.outcome)
        assertEquals("no radio", report.reason)
        assertEquals(listOf(9L to 7), store.failed)
    }

    @Test
    fun `quick reply persistence failure is explicit`() {
        store.failPersist = true
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.PERSIST_FAILED, report.outcome)
        assertEquals(0, sender.calls)
    }

    @Test
    fun `quick reply rejects an inactive subscription`() {
        active = listOf(sub(2))
        val report = coordinator().send("+15551234567", "hello", 1)
        assertEquals(MmsQuickReplyOutcome.REJECTED, report.outcome)
        assertTrue(order.isEmpty())
    }

    @Test
    fun `quick reply rejects an empty body or address`() {
        assertEquals(
            MmsQuickReplyOutcome.REJECTED,
            coordinator().send("", "hello", 1).outcome
        )
        assertEquals(
            MmsQuickReplyOutcome.REJECTED,
            coordinator().send("+15551234567", "  ", 1).outcome
        )
        assertTrue(order.isEmpty())
    }
}
