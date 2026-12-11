package org.novadialer.phone.mms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MmsPduTest {

    private val parser = WapMmsPduParser()

    private fun notification(bytes: ByteArray, subId: Int = 1): WapPushNotification {
        val result = parser.parsePush(bytes, subId)
        assertTrue("expected parsed, got $result", result is PushParseResult.Parsed)
        return (result as PushParseResult.Parsed).notification
    }

    private fun retrieve(bytes: ByteArray): RetrievedMms {
        val result = parser.parseRetrieve(bytes)
        assertTrue("expected parsed, got $result", result is RetrieveParseResult.Parsed)
        return (result as RetrieveParseResult.Parsed).message
    }

    private fun assertMalformedPush(bytes: ByteArray) {
        assertTrue(parser.parsePush(bytes, 1) is PushParseResult.Malformed)
    }

    private fun assertMalformedRetrieve(bytes: ByteArray) {
        assertTrue(parser.parseRetrieve(bytes) is RetrieveParseResult.Malformed)
    }

    // ------------------------------------------------------------ notification

    @Test
    fun `notification fields are decoded`() {
        val n = notification(
            MmsPduFixtures.notification(
                transactionId = "N7-2",
                messageId = "mms-id-7",
                contentLocation = "http://10.0.2.2:9000/retrieve/tok",
                from = "+12025550101",
                subject = "Example MMS",
                messageSize = 4096,
                expiry = 3600
            )
        )
        assertEquals("N7-2", n.transactionId)
        assertEquals("mms-id-7", n.messageId)
        assertEquals("http://10.0.2.2:9000/retrieve/tok", n.contentLocation)
        assertEquals("+12025550101", n.from)
        assertEquals("Example MMS", n.subject)
        assertEquals(4096L, n.messageSize)
        assertEquals(3600L, n.expiry)
        assertEquals(1, n.subscriptionId)
        assertEquals(64, n.rawPushSha256.length)
    }

    @Test
    fun `notification optional fields may be absent`() {
        val n = notification(
            MmsPduFixtures.notification(messageId = null, contentLocation = null, subject = null)
        )
        assertNull(n.messageId)
        assertNull(n.contentLocation)
        assertNull(n.subject)
    }

    @Test
    fun `empty push is malformed`() {
        assertMalformedPush(ByteArray(0))
    }

    @Test
    fun `oversized push is malformed`() {
        assertMalformedPush(ByteArray((MMS_MAX_PUSH_BYTES + 1).toInt()))
    }

    @Test
    fun `push with the wrong message type is malformed`() {
        val bytes = MmsPduFixtures.retrieve()
        assertMalformedPush(bytes)
    }

    @Test
    fun `truncated push is malformed`() {
        assertMalformedPush(MmsPduFixtures.notification(truncate = true))
    }

    @Test
    fun `unknown notification header is malformed`() {
        assertMalformedPush(MmsPduFixtures.notification(unknownHeader = true))
    }

    @Test
    fun `notification without transaction id is malformed`() {
        assertMalformedPush(MmsPduFixtures.notification(transactionId = ""))
    }

    // ---------------------------------------------------------------- retrieve

    @Test
    fun `retrieve multipart decodes ordered parts`() {
        val m = retrieve(
            MmsPduFixtures.retrieve(
                parts = listOf(
                    MmsPduFixtures.TestPart("text/plain", text = "Hello "),
                    MmsPduFixtures.TestPart("text/plain", text = "world"),
                    MmsPduFixtures.TestPart(
                        "image/png",
                        data = byteArrayOf(1, 2, 3, 4)
                    )
                )
            )
        )
        assertEquals(3, m.parts.size)
        assertEquals(listOf(0, 1, 2), m.parts.map { it.seq })
        assertEquals("Hello world", m.textPreview)
        assertEquals("text/plain", m.parts[0].contentType)
        assertTrue(m.parts[2].data!!.contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertNull(m.parts[2].text)
        assertEquals("mms-fixture-1", m.messageId)
        assertEquals("+12025550101", m.from)
        assertEquals(listOf("+12025550199"), m.to)
        assertEquals(64, m.rawSha256.length)
    }

    @Test
    fun `retrieve text part keeps its charset`() {
        val m = retrieve(
            MmsPduFixtures.retrieve(
                parts = listOf(MmsPduFixtures.TestPart("text/plain", text = "héllo", charset = 106))
            )
        )
        assertEquals("héllo", m.parts.single().text)
        assertEquals(106, m.parts.single().charset)
    }

    @Test
    fun `retrieve single part body is bounded and decoded`() {
        val m = retrieve(MmsPduFixtures.retrieveSinglePart(body = "hello".toByteArray()))
        assertEquals(1, m.parts.size)
        assertEquals("hello", m.parts.single().text)
    }

    @Test
    fun `empty retrieve is malformed`() {
        assertMalformedRetrieve(ByteArray(0))
    }

    @Test
    fun `retrieve with the wrong message type is malformed`() {
        assertMalformedRetrieve(MmsPduFixtures.notification())
    }

    @Test
    fun `multipart without parts is malformed`() {
        assertMalformedRetrieve(MmsPduFixtures.retrieve(partCountOverride = 0))
    }

    @Test
    fun `multipart over the part cap is malformed`() {
        assertMalformedRetrieve(MmsPduFixtures.retrieve(partCountOverride = MMS_MAX_PARTS + 1))
    }

    @Test
    fun `truncated retrieve is malformed`() {
        assertMalformedRetrieve(MmsPduFixtures.retrieve(truncate = true))
    }

    @Test
    fun `trailing bytes after the body are malformed`() {
        assertMalformedRetrieve(MmsPduFixtures.retrieve(trailingGarbage = true))
    }

    @Test
    fun `retrieve without content type is malformed`() {
        val bytes = MmsPduFixtures.retrieve()
        // The content type text string is the last header; corrupt it to empty.
        val index = bytes.indexOfSubsequence("application/vnd.wap.multipart.mixed".toByteArray())
        assertTrue(index > 0)
        val corrupted = bytes.copyOfRange(0, index) + byteArrayOf(0)
        assertMalformedRetrieve(corrupted)
    }

    @Test
    fun `parsed parts never contain a negative length`() {
        val m = retrieve(MmsPduFixtures.retrieve())
        assertNotNull(m.parts.firstOrNull())
        m.parts.forEach { part ->
            assertTrue((part.data?.size ?: 0) >= 0)
        }
    }

    private fun ByteArray.indexOfSubsequence(needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > size) return -1
        for (start in 0..size - needle.size) {
            var match = true
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) {
                    match = false
                    break
                }
            }
            if (match) return start
        }
        return -1
    }
}
