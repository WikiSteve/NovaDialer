package org.novadialer.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultipartAssemblerTest {

    private fun part(
        body: String,
        timestamp: Long = 1_000L,
        address: String? = "15551234567",
        subscription: Int = 1,
        pdu: String = "pdu-$body"
    ) = InboundSmsPart(
        originatingAddress = address,
        displayOriginatingAddress = address,
        body = body,
        timestampMillis = timestamp,
        subscriptionId = subscription,
        pduSha256 = pdu
    )

    private fun complete(parts: List<InboundSmsPart>): AssembledSms =
        (MultipartAssembler.assemble(parts) as AssemblyResult.Complete).message

    @Test
    fun `single part is complete`() {
        val message = complete(listOf(part("hello")))
        assertEquals("hello", message.body)
        assertEquals(1, message.partCount)
    }

    @Test
    fun `multipart parts aggregate into one message`() {
        val message = complete(listOf(part("Hello ", pdu = "p1"), part("world", pdu = "p2")))
        assertEquals("Hello world", message.body)
        assertEquals(2, message.partCount)
    }

    @Test
    fun `platform order is preserved and never re-sorted`() {
        // The Android InboundSmsHandler already sequence-ordered the PDUs.
        val message = complete(listOf(part("B", pdu = "p1"), part("A", pdu = "p2")))
        assertEquals("BA", message.body)
    }

    @Test
    fun `empty part list is invalid`() {
        assertTrue(MultipartAssembler.assemble(emptyList()) is AssemblyResult.Invalid)
    }

    @Test
    fun `inconsistent sender is invalid`() {
        val result = MultipartAssembler.assemble(
            listOf(part("a", address = "111"), part("b", address = "222"))
        )
        assertTrue(result is AssemblyResult.Invalid)
    }

    @Test
    fun `inconsistent subscription is invalid`() {
        val result = MultipartAssembler.assemble(
            listOf(part("a", subscription = 1), part("b", subscription = 2))
        )
        assertTrue(result is AssemblyResult.Invalid)
    }

    @Test
    fun `missing sender is invalid`() {
        assertTrue(MultipartAssembler.assemble(listOf(part("a", address = null))) is AssemblyResult.Invalid)
    }

    @Test
    fun `empty body part is invalid`() {
        assertTrue(MultipartAssembler.assemble(listOf(part("a"), part(""))) is AssemblyResult.Invalid)
    }

    @Test
    fun `redelivery of the same pdus yields the same delivery id`() {
        val parts = listOf(part("a", pdu = "p1"), part("b", pdu = "p2"))
        assertEquals(complete(parts).deliveryId, complete(parts.reversed()).deliveryId)
    }

    @Test
    fun `identical bodies in independent messages keep distinct ids`() {
        val one = complete(listOf(part("same", pdu = "pdu-one")))
        val two = complete(listOf(part("same", pdu = "pdu-two")))
        assertEquals(one.body, two.body)
        assertNotEquals(one.deliveryId, two.deliveryId)
    }

    @Test
    fun `same body different timestamp is distinct`() {
        val one = complete(listOf(part("same", timestamp = 1_000L)))
        val two = complete(listOf(part("same", timestamp = 2_000L)))
        assertNotEquals(one.deliveryId, two.deliveryId)
    }
}
