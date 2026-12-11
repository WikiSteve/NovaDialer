package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class QuickReplyTest {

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

    private fun sub(id: Int, slot: Int = 0) = ActiveSubscription(id, slot, "Carrier $id", "SIM $id")

    private fun request(
        scheme: String = "sms",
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

    private fun sip(id: String, domain: String) = SipEndpoint(id, domain, "SIP $id")

    // ---------------------------------------------------------------- parser

    @Test
    fun `parser requires the exact platform action`() {
        assertNull(
            RespondViaMessageParser.parse(
                action = "android.intent.action.SENDTO",
                data = "sms:+15551234567",
                text = "hi"
            )
        )
        assertNull(RespondViaMessageParser.parse(action = null, data = "sms:1", text = "hi"))
    }

    @Test
    fun `parser reads recipient uri and text`() {
        val parsed = RespondViaMessageParser.parse(
            action = RespondViaMessageParser.ACTION,
            data = "sms:+15551234567?body=ignored",
            text = "on my way"
        )
        assertEquals("+15551234567", parsed?.address)
        assertEquals("sms", parsed?.scheme)
        assertEquals("on my way", parsed?.body)
    }

    @Test
    fun `parser handles tel and sip recipient uris`() {
        val tel = RespondViaMessageParser.parse(
            action = RespondViaMessageParser.ACTION,
            data = "tel:+15551234567",
            text = "hi"
        )
        assertEquals("+15551234567", tel?.address)
        assertEquals("tel", tel?.scheme)

        val sip = RespondViaMessageParser.parse(
            action = RespondViaMessageParser.ACTION,
            data = "sip:alice@pbx.local",
            text = "hi"
        )
        assertEquals("alice@pbx.local", sip?.address)
        assertEquals("sip", sip?.scheme)
    }

    @Test
    fun `parser keeps the subject and a valid subscription hint`() {
        val parsed = RespondViaMessageParser.parse(
            action = RespondViaMessageParser.ACTION,
            data = "sms:123",
            text = "hi",
            subject = "subject",
            subscriptionHint = 4
        )
        assertEquals("subject", parsed?.subject)
        assertEquals(4, parsed?.subscriptionHint)

        val invalid = RespondViaMessageParser.parse(
            action = RespondViaMessageParser.ACTION,
            data = "sms:123",
            text = "hi",
            subscriptionHint = NO_SUBSCRIPTION_ID
        )
        assertNull(invalid?.subscriptionHint)
    }

    @Test
    fun `parser rejects empty body and empty address`() {
        assertNull(
            RespondViaMessageParser.parse(
                action = RespondViaMessageParser.ACTION,
                data = "sms:123",
                text = "  "
            )
        )
        assertNull(
            RespondViaMessageParser.parse(
                action = RespondViaMessageParser.ACTION,
                data = "sms:",
                text = "hi"
            )
        )
        assertNull(
            RespondViaMessageParser.parse(
                action = RespondViaMessageParser.ACTION,
                data = null,
                text = "hi"
            )
        )
    }

    // ---------------------------------------------------------------- transport

    @Test
    fun `scheme decides the transport`() {
        assertEquals(
            QuickReplyTransport.SIP_MESSAGE,
            QuickReplyTransportResolver.resolve("sip", "a@b")
        )
        assertEquals(
            QuickReplyTransport.SIP_MESSAGE,
            QuickReplyTransportResolver.resolve("sips", "a@b")
        )
        assertEquals(
            QuickReplyTransport.SIM_SMS,
            QuickReplyTransportResolver.resolve("sms", "1")
        )
        assertEquals(
            QuickReplyTransport.SIM_SMS,
            QuickReplyTransportResolver.resolve("tel", "1")
        )
        assertEquals(
            QuickReplyTransport.UNSUPPORTED,
            QuickReplyTransportResolver.resolve("mms", "1")
        )
        assertEquals(
            QuickReplyTransport.UNSUPPORTED,
            QuickReplyTransportResolver.resolve("http", "1")
        )
    }

    // ---------------------------------------------------------------- router

    @Test
    fun `SIP quick reply matches the endpoint domain`() {
        val route = QuickReplyRouter.route(
            request = request(scheme = "sip", address = "alice@pbx.local"),
            activeSubscriptions = emptyList(),
            sipEndpoints = listOf(sip("acc-1", "pbx.local"), sip("acc-2", "other.local"))
        )
        assertEquals(QuickReplyRoute.Sip("alice@pbx.local", sip("acc-1", "pbx.local")), route)
    }

    @Test
    fun `SIP quick reply prefers the live call account`() {
        val route = QuickReplyRouter.route(
            request = request(scheme = "sip", address = "alice@pbx.local"),
            activeSubscriptions = emptyList(),
            sipEndpoints = listOf(sip("acc-1", "pbx.local"), sip("acc-2", "pbx.local")),
            activeSipAccountId = "acc-2"
        )
        assertTrue(route is QuickReplyRoute.Sip)
        assertEquals("acc-2", (route as QuickReplyRoute.Sip).endpoint.accountId)
    }

    @Test
    fun `SIP quick reply rejects an ambiguous or unknown domain`() {
        val ambiguous = QuickReplyRouter.route(
            request = request(scheme = "sip", address = "alice@pbx.local"),
            activeSubscriptions = emptyList(),
            sipEndpoints = listOf(sip("acc-1", "pbx.local"), sip("acc-2", "pbx.local"))
        )
        assertTrue(ambiguous is QuickReplyRoute.Rejected)

        val unknown = QuickReplyRouter.route(
            request = request(scheme = "sip", address = "alice@pbx.local"),
            activeSubscriptions = emptyList(),
            sipEndpoints = listOf(sip("acc-1", "other.local"))
        )
        assertTrue(unknown is QuickReplyRoute.Rejected)
    }

    @Test
    fun `SIM quick reply uses only an explicitly named active subscription`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 2),
            activeSubscriptions = listOf(sub(1), sub(2)),
            sipEndpoints = listOf(sip("acc-1", "pbx.local"))
        )
        assertTrue(route is QuickReplyRoute.SimSms)
        assertEquals(2, (route as QuickReplyRoute.SimSms).subscription.subscriptionId)
    }

    @Test
    fun `SIM quick reply without a hint opens the picker instead of a default SIM`() {
        val route = QuickReplyRouter.route(
            request = request(hint = null),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList()
        )
        assertTrue(route is QuickReplyRoute.NeedsSimSelection)
    }

    @Test
    fun `SIM quick reply with a stale hint opens the picker`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 9),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList()
        )
        assertTrue(route is QuickReplyRoute.NeedsSimSelection)
    }

    @Test
    fun `SIM quick reply without active SIMs is rejected`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 1),
            activeSubscriptions = emptyList(),
            sipEndpoints = emptyList()
        )
        assertTrue(route is QuickReplyRoute.Rejected)
    }

    @Test
    fun `SIM quick reply never consults SIP state`() {
        val route = QuickReplyRouter.route(
            request = request(hint = 1),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList(),
            activeSipAccountId = null
        )
        assertTrue(route is QuickReplyRoute.SimSms)
    }

    @Test
    fun `SIP quick reply ignores SIM subscription state and hints`() {
        val route = QuickReplyRouter.route(
            request = request(scheme = "sip", address = "alice@pbx.local", hint = 1),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = listOf(sip("acc-1", "pbx.local"))
        )
        assertTrue(route is QuickReplyRoute.Sip)
    }

    @Test
    fun `MMS quick reply is explicitly unsupported`() {
        val route = QuickReplyRouter.route(
            request = request(scheme = "mms", address = "123"),
            activeSubscriptions = listOf(sub(1)),
            sipEndpoints = emptyList()
        )
        assertTrue(route is QuickReplyRoute.Rejected)
    }

    // ---------------------------------------------------------------- SIP persistence

    private class FakeSipStore(private val order: MutableList<String>) : SipMessageStore {
        val statuses = mutableListOf<Triple<String, SipMessageStatus, String>>()
        var failPersist = false
        var adoptResult = true

        override fun persistQueued(
            accountId: String,
            address: String,
            displayName: String,
            body: String,
            token: String
        ): String {
            order.add("persist:$accountId:$address:$token")
            if (failPersist) throw IOException("db write failed")
            return "local-1"
        }

        override fun adoptExternalId(localId: String, externalId: String): Boolean {
            order.add("adopt:$localId:$externalId")
            return adoptResult
        }

        override fun updateStatus(messageId: String, status: SipMessageStatus, errorDetail: String) {
            order.add("status:$messageId:$status")
            statuses.add(Triple(messageId, status, errorDetail))
        }
    }

    private class FakeSipDispatcher(private val order: MutableList<String>) : SipMessageDispatcher {
        var result: SipDispatchResult = SipDispatchResult.Dispatched("sip-msg-1")
        var calls = 0

        override fun dispatch(accountId: String, target: String, body: String): SipDispatchResult {
            order.add("dispatch:$accountId:$target:$body")
            calls++
            return result
        }
    }

    private val order = mutableListOf<String>()
    private val sipStore = FakeSipStore(order)
    private val sipDispatcher = FakeSipDispatcher(order)

    private fun sipCoordinator(gate: SmsRoleGate = FakeGate()) = SipQuickReplyCoordinator(
        roleGate = gate,
        store = sipStore,
        dispatcher = sipDispatcher,
        tokenFactory = { "quick-token" }
    )

    @Test
    fun `SIP quick reply persists QUEUED before dispatch`() {
        val report = sipCoordinator().send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.DISPATCHED, report.outcome)
        assertEquals("sip-msg-1", report.messageId)
        assertEquals("persist:acc-1:alice@pbx.local:quick-token", order[0])
        assertEquals("dispatch:acc-1:alice@pbx.local:hello", order[1])
        assertEquals(
            Triple("sip-msg-1", SipMessageStatus.SENDING, ""),
            sipStore.statuses.single()
        )
    }

    @Test
    fun `SIP quick reply experiment off persists and dispatches nothing`() {
        val report = sipCoordinator(FakeGate(experiment = false))
            .send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.DISABLED, report.outcome)
        assertTrue(order.isEmpty())
    }

    @Test
    fun `SIP quick reply role loss at entry persists nothing`() {
        val report = sipCoordinator(FakeGate(roleAnswers = listOf(false)))
            .send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.NOT_ROLE_OWNER, report.outcome)
        assertTrue(order.isEmpty())
        assertEquals(0, sipDispatcher.calls)
    }

    @Test
    fun `SIP quick reply role loss after persist fails the row and skips dispatch`() {
        val report = sipCoordinator(FakeGate(roleAnswers = listOf(true, false)))
            .send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.NOT_ROLE_OWNER, report.outcome)
        assertEquals(0, sipDispatcher.calls)
        assertEquals(
            Triple("local-1", SipMessageStatus.FAILED, "SMS role lost before SIP dispatch"),
            sipStore.statuses.single()
        )
    }

    @Test
    fun `SIP quick reply dispatch failure marks the row failed`() {
        sipDispatcher.result = SipDispatchResult.Failed("not registered")
        val report = sipCoordinator().send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.REJECTED, report.outcome)
        assertEquals("not registered", report.reason)
        assertEquals(
            Triple("local-1", SipMessageStatus.FAILED, "not registered"),
            sipStore.statuses.single()
        )
    }

    @Test
    fun `SIP quick reply persistence failure is explicit`() {
        sipStore.failPersist = true
        val report = sipCoordinator().send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.PERSIST_FAILED, report.outcome)
        assertEquals(0, sipDispatcher.calls)
    }

    @Test
    fun `SIP quick reply id conflict fails the row`() {
        sipStore.adoptResult = false
        val report = sipCoordinator().send("acc-1", "alice@pbx.local", "Alice", "hello")
        assertEquals(SipQuickReplyOutcome.REJECTED, report.outcome)
        assertEquals(
            Triple("local-1", SipMessageStatus.FAILED, "SIP message id conflict"),
            sipStore.statuses.single()
        )
    }

    @Test
    fun `dispatch result maps to the initial status`() {
        assertEquals(
            SipMessageStatus.SENDING,
            SipDispatchResult.Dispatched("id").initialStatus()
        )
        assertEquals(
            SipMessageStatus.FAILED,
            SipDispatchResult.Failed("reason").initialStatus()
        )
    }
}
