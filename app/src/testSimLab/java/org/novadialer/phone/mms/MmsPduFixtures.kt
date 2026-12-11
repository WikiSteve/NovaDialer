package org.novadialer.phone.mms

import java.io.ByteArrayOutputStream

/**
 * Test-only OMA MMS encapsulation encoder. It is the inverse of the parser's
 * bounded reader and deliberately independent from it (no parser code reused).
 */
object MmsPduFixtures {

    const val NOTIFICATION_IND = 0x82
    const val RETRIEVE_CONF = 0x84

    private const val HEADER_MESSAGE_TYPE = 0x8C
    private const val HEADER_TRANSACTION_ID = 0x98
    private const val HEADER_MESSAGE_ID = 0x8B
    private const val HEADER_CONTENT_LOCATION = 0x83
    private const val HEADER_FROM = 0x89
    private const val HEADER_SUBJECT = 0x96
    private const val HEADER_MESSAGE_SIZE = 0x8E
    private const val HEADER_EXPIRY = 0x88
    private const val HEADER_CONTENT_TYPE = 0x84
    private const val HEADER_TO = 0x97
    private const val HEADER_DATE = 0x85

    private const val PART_CONTENT_TYPE = 0x84
    private const val PART_NAME = 0x85
    private const val PARAM_CHARSET = 0x81

    fun notification(
        transactionId: String = "N1-1",
        messageId: String? = "mms-fixture-1",
        contentLocation: String? = "http://10.0.2.2:8080/retrieve/token-1",
        from: String = "+12025550101",
        subject: String? = null,
        messageSize: Long = 512,
        expiry: Long? = 3600,
        unknownHeader: Boolean = false,
        truncate: Boolean = false
    ): ByteArray {
        val out = Encoder()
        out.header(HEADER_MESSAGE_TYPE, NOTIFICATION_IND)
        out.text(HEADER_TRANSACTION_ID, transactionId)
        messageId?.let { out.text(HEADER_MESSAGE_ID, it) }
        contentLocation?.let { out.text(HEADER_CONTENT_LOCATION, it) }
        out.encodedString(HEADER_FROM, from)
        subject?.let { out.encodedString(HEADER_SUBJECT, it) }
        out.long(HEADER_MESSAGE_SIZE, messageSize)
        expiry?.let { out.long(HEADER_EXPIRY, it) }
        if (unknownHeader) out.header(0x7F, 0x01)
        val bytes = out.toByteArray()
        return if (truncate) bytes.copyOf(bytes.size - 1) else bytes
    }

    class TestPart(
        val contentType: String,
        val text: String? = null,
        val data: ByteArray? = null,
        val name: String? = null,
        val charset: Int? = if (text != null) 106 else null
    )

    fun retrieve(
        transactionId: String = "N1-1",
        messageId: String? = "mms-fixture-1",
        from: String = "+12025550101",
        to: List<String> = listOf("+12025550199"),
        date: Long = 1_700_000_000L,
        contentType: String = "application/vnd.wap.multipart.mixed",
        parts: List<TestPart> = listOf(
            TestPart("text/plain", text = "Example MMS fixture"),
            TestPart("image/png", data = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        ),
        partCountOverride: Int? = null,
        truncate: Boolean = false,
        trailingGarbage: Boolean = false
    ): ByteArray {
        val out = Encoder()
        out.header(HEADER_MESSAGE_TYPE, RETRIEVE_CONF)
        out.text(HEADER_TRANSACTION_ID, transactionId)
        messageId?.let { out.text(HEADER_MESSAGE_ID, it) }
        out.encodedString(HEADER_FROM, from)
        to.forEach { out.encodedString(HEADER_TO, it) }
        out.long(HEADER_DATE, date)
        out.text(HEADER_CONTENT_TYPE, contentType)

        out.byte(partCountOverride ?: parts.size)
        parts.forEach { part ->
            val headerBytes = Encoder().apply {
                byte(PART_CONTENT_TYPE)
                rawText(part.contentType)
                if (part.charset != null) {
                    byte(PARAM_CHARSET)
                    shortInteger(part.charset)
                }
                part.name?.let {
                    byte(PART_NAME)
                    rawText(it)
                }
            }.toByteArray()

            out.byte(headerBytes.size)
            out.raw(headerBytes)
            val body = part.text?.toByteArray(Charsets.UTF_8) ?: part.data ?: ByteArray(0)
            out.valueLength(body.size)
            out.raw(body)
        }
        val bytes = out.toByteArray()
        return when {
            trailingGarbage -> bytes + byteArrayOf(0x00)
            truncate -> bytes.copyOf(bytes.size - 1)
            else -> bytes
        }
    }

    /** Single-part retrieve body (no multipart). */
    fun retrieveSinglePart(
        contentType: String = "text/plain",
        body: ByteArray = "hello".toByteArray()
    ): ByteArray {
        val out = Encoder()
        out.header(HEADER_MESSAGE_TYPE, RETRIEVE_CONF)
        out.text(HEADER_TRANSACTION_ID, "N1-1")
        out.encodedString(HEADER_FROM, "+12025550101")
        out.text(HEADER_CONTENT_TYPE, contentType)
        out.valueLength(body.size)
        out.raw(body)
        return out.toByteArray()
    }

    private class Encoder {
        private val out = ByteArrayOutputStream()

        fun byte(value: Int) = out.write(value and 0xFF)

        fun raw(bytes: ByteArray) = out.write(bytes)

        fun header(name: Int, value: Int) {
            byte(name)
            byte(value)
        }

        fun text(name: Int, value: String) {
            byte(name)
            rawText(value)
        }

        fun rawText(value: String) {
            raw(value.toByteArray(Charsets.ISO_8859_1))
            byte(0)
        }

        fun encodedString(name: Int, value: String) {
            byte(name)
            val bytes = value.toByteArray(Charsets.UTF_8)
            valueLength(bytes.size + 2)
            byte(106) // UTF-8 MIBenum
            raw(bytes)
            byte(0)
        }

        fun long(name: Int, value: Long) {
            byte(name)
            val bytes = minimalBytes(value)
            valueLength(bytes.size)
            raw(bytes)
        }

        fun shortInteger(value: Int) {
            byte(0x80 or (value and 0x7F))
        }

        fun valueLength(length: Int) {
            if (length <= 0x7F) {
                byte(length)
            } else {
                byte(((length shr 7) and 0x7F) or 0x80)
                byte(length and 0x7F)
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun minimalBytes(value: Long): ByteArray {
            if (value == 0L) return byteArrayOf(0)
            val bytes = ArrayList<Byte>()
            var remaining = value
            while (remaining > 0) {
                bytes.add(0, (remaining and 0xFF).toByte())
                remaining = remaining shr 8
            }
            return bytes.toByteArray()
        }
    }
}
