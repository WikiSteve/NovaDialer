package org.novadialer.phone.mms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MmsIdentityTest {

    private fun identity(
        subId: Int = 1,
        address: String? = "+12025550101",
        messageId: String? = "m-1",
        transactionId: String? = "t-1",
        contentLocation: String? = "http://10.0.2.2/retrieve/1",
        pushSha: String = "aa"
    ) = MmsIdentity.inbound(subId, address, messageId, transactionId, contentLocation, pushSha)

    @Test
    fun `redelivery of the same push has the same identity`() {
        assertEquals(identity(), identity())
    }

    @Test
    fun `different raw push bytes keep equal-body messages distinct`() {
        assertNotEquals(identity(pushSha = "aa"), identity(pushSha = "bb"))
    }

    @Test
    fun `different transaction id is a different message`() {
        assertNotEquals(identity(transactionId = "t-1"), identity(transactionId = "t-2"))
    }

    @Test
    fun `different message id is a different message`() {
        assertNotEquals(identity(messageId = "m-1"), identity(messageId = "m-2"))
    }

    @Test
    fun `different content location is a different message`() {
        assertNotEquals(
            identity(contentLocation = "http://a/1"),
            identity(contentLocation = "http://a/2")
        )
    }

    @Test
    fun `different subscription is a different message`() {
        assertNotEquals(identity(subId = 1), identity(subId = 2))
    }

    @Test
    fun `missing fields normalize to the dash placeholder consistently`() {
        val missing = identity(messageId = null, transactionId = null, contentLocation = null)
        assertEquals(missing, identity(messageId = "", transactionId = " ", contentLocation = ""))
    }

    @Test
    fun `address normalization keeps phone digits and a leading plus`() {
        assertEquals("+12025550101", MmsIdentity.normalizeAddress("+1 (202) 555-0101"))
        assertEquals("12025550101", MmsIdentity.normalizeAddress("1-202-555-0101"))
        assertEquals("+12025550101", MmsIdentity.normalizeAddress(" +1 202 555 0101 "))
    }

    @Test
    fun `address normalization lower-cases non phone addresses`() {
        assertEquals("alice@example.com", MmsIdentity.normalizeAddress("Alice@Example.COM"))
        assertEquals("", MmsIdentity.normalizeAddress(null))
        assertEquals("", MmsIdentity.normalizeAddress("   "))
    }

    @Test
    fun `equal normalized addresses share an identity`() {
        assertEquals(
            identity(address = "+1 (202) 555-0101"),
            identity(address = "+12025550101")
        )
    }
}
