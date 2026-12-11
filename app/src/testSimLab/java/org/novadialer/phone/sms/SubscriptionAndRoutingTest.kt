package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionAndRoutingTest {

    private fun sub(id: Int, slot: Int = 0, label: String = "SIM $id") = ActiveSubscription(
        subscriptionId = id,
        slotIndex = slot,
        carrierName = "Carrier $id",
        displayName = label
    )

    @Test
    fun `explicit choice selects the matching active subscription`() {
        val result = SubscriptionSelector.select(listOf(sub(1), sub(2)), chosenSubscriptionId = 2)
        assertTrue(result is SubscriptionSelection.Selected)
        assertEquals(2, (result as SubscriptionSelection.Selected).subscription.subscriptionId)
    }

    @Test
    fun `no choice is rejected even when exactly one subscription is active`() {
        val result = SubscriptionSelector.select(listOf(sub(7)), chosenSubscriptionId = null)
        assertTrue(result is SubscriptionSelection.Rejected)
    }

    @Test
    fun `invalid subscription id is rejected`() {
        val result = SubscriptionSelector.select(listOf(sub(7)), chosenSubscriptionId = NO_SUBSCRIPTION_ID)
        assertTrue(result is SubscriptionSelection.Rejected)
    }

    @Test
    fun `stale choice is rejected instead of falling back to another subscription`() {
        val result = SubscriptionSelector.select(listOf(sub(1), sub(2)), chosenSubscriptionId = 3)
        assertTrue(result is SubscriptionSelection.Rejected)
        assertEquals("chosen SIM subscription is not active", (result as SubscriptionSelection.Rejected).reason)
    }

    @Test
    fun `no active subscription is rejected`() {
        val result = SubscriptionSelector.select(emptyList(), chosenSubscriptionId = 1)
        assertTrue(result is SubscriptionSelection.Rejected)
    }

    @Test
    fun `SIM route needs an explicit subscription`() {
        val route = OutboundSmsRouter.route(
            requested = OutboundTransport.SIM_SMS,
            activeSubscriptions = listOf(sub(1)),
            chosenSubscriptionId = null
        )
        assertTrue(route is OutboundRoute.Rejected)
    }

    @Test
    fun `SIM route carries the chosen subscription`() {
        val route = OutboundSmsRouter.route(
            requested = OutboundTransport.SIM_SMS,
            activeSubscriptions = listOf(sub(1), sub(2)),
            chosenSubscriptionId = 2
        )
        assertTrue(route is OutboundRoute.SimSms)
        assertEquals(2, (route as OutboundRoute.SimSms).subscription.subscriptionId)
    }

    @Test
    fun `SIP route is independent of SIM state`() {
        val route = OutboundSmsRouter.route(
            requested = OutboundTransport.SIP_MESSAGE,
            activeSubscriptions = emptyList(),
            chosenSubscriptionId = null
        )
        assertEquals(OutboundRoute.SipMessage, route)
    }

    @Test
    fun `SIP route ignores a subscription choice`() {
        val route = OutboundSmsRouter.route(
            requested = OutboundTransport.SIP_MESSAGE,
            activeSubscriptions = listOf(sub(1)),
            chosenSubscriptionId = 1
        )
        assertEquals(OutboundRoute.SipMessage, route)
    }

    @Test
    fun `parses smsto uri with body`() {
        val target = SmsComposeTargetParser.parse("smsto:+15551234567?body=hello%20world")
        assertEquals("+15551234567", target?.address)
        assertEquals("hello world", target?.body)
    }

    @Test
    fun `parses sms uri and keeps plus literal`() {
        val target = SmsComposeTargetParser.parse("sms:+15551234567?body=a+b")
        assertEquals("+15551234567", target?.address)
        assertEquals("a+b", target?.body)
    }

    @Test
    fun `send body extra wins over query body`() {
        val target = SmsComposeTargetParser.parse("sms:123?body=old", bodyExtra = "new")
        assertEquals("123", target?.address)
        assertEquals("new", target?.body)
    }

    @Test
    fun `rejects non sms uri`() {
        assertNull(SmsComposeTargetParser.parse("tel:123"))
        assertNull(SmsComposeTargetParser.parse("sip:100@pbx.local"))
    }

    @Test
    fun `rejects empty address`() {
        assertNull(SmsComposeTargetParser.parse("sms:?body=hello"))
        assertNull(SmsComposeTargetParser.parse(null))
    }
}
