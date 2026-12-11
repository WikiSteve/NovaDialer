package org.novadialer.phone.mms

/**
 * Bounded, Android-free OMA MMS encapsulation parser for the parts this
 * packet uses: m-notification-ind (WAP push) and m-retrieve-conf (download).
 *
 * It is deliberately fail-closed: unknown header names, truncated values,
 * oversized lengths, too many parts or trailing bytes are explicit
 * [MmsPduException]s, never a partially accepted message.
 *
 * Only the standard library is used so the parser runs in host JVM tests.
 */
class WapMmsPduParser : MmsPushParser, MmsRetrieveParser {

    override fun parsePush(data: ByteArray, subscriptionId: Int): PushParseResult {
        if (data.isEmpty()) return PushParseResult.Malformed("empty push payload")
        if (data.size > MMS_MAX_PUSH_BYTES) return PushParseResult.Malformed("push payload too large")
        return try {
            val reader = Reader(data)
            val messageType = reader.readMessageType()
            if (messageType != MESSAGE_TYPE_NOTIFICATION_IND) {
                return PushParseResult.Malformed("not m-notification-ind: 0x%02x".format(messageType))
            }

            var transactionId: String? = null
            var messageId: String? = null
            var contentLocation: String? = null
            var from: String? = null
            var subject: String? = null
            var messageSize = -1L
            var expiry: Long? = null
            var headers = 1

            while (reader.hasRemaining()) {
                if (++headers > MMS_MAX_HEADERS) throw MmsPduException("too many headers")
                when (val field = reader.readByte()) {
                    HEADER_TRANSACTION_ID -> transactionId = reader.readTextString()
                    HEADER_MESSAGE_ID -> messageId = reader.readTextString()
                    HEADER_CONTENT_LOCATION -> contentLocation = reader.readTextString()
                    HEADER_FROM -> from = reader.readEncodedString()
                    HEADER_SUBJECT -> subject = reader.readEncodedString()
                    HEADER_MESSAGE_SIZE -> messageSize = reader.readLongInteger()
                    HEADER_EXPIRY -> expiry = reader.readLongInteger()
                    HEADER_MESSAGE_CLASS -> reader.readTextString()
                    HEADER_MMS_VERSION -> reader.readShortInteger()
                    HEADER_DELIVERY_REPORT,
                    HEADER_READ_REPORT,
                    HEADER_PRIORITY -> reader.readByte()
                    else -> throw MmsPduException("unknown notification header 0x%02x".format(field))
                }
            }

            if (transactionId.isNullOrBlank()) {
                return PushParseResult.Malformed("notification has no transaction id")
            }
            PushParseResult.Parsed(
                WapPushNotification(
                    transactionId = transactionId,
                    messageId = messageId,
                    contentLocation = contentLocation,
                    from = from,
                    subject = subject,
                    messageSize = messageSize,
                    expiry = expiry,
                    subscriptionId = subscriptionId,
                    rawPushSha256 = MmsDigest.sha256(data)
                )
            )
        } catch (e: MmsPduException) {
            PushParseResult.Malformed(e.message ?: "malformed push")
        }
    }

    override fun parseRetrieve(data: ByteArray): RetrieveParseResult {
        if (data.isEmpty()) return RetrieveParseResult.Malformed("empty retrieve payload")
        if (data.size > MMS_MAX_RETRIEVE_BYTES) {
            return RetrieveParseResult.Malformed("retrieve payload too large")
        }
        return try {
            val reader = Reader(data)
            val messageType = reader.readMessageType()
            if (messageType != MESSAGE_TYPE_RETRIEVE_CONF) {
                return RetrieveParseResult.Malformed("not m-retrieve-conf: 0x%02x".format(messageType))
            }

            var transactionId: String? = null
            var messageId: String? = null
            var subject: String? = null
            var from: String? = null
            val to = ArrayList<String>()
            var date: Long? = null
            var contentType: ContentTypeValue? = null
            var headers = 1

            // The body follows the headers with no length prefix. As in the
            // platform parser, the first byte that is not a known header name
            // starts the body.
            while (reader.hasRemaining()) {
                val field = reader.peek()
                if (!isRetrieveHeader(field)) break
                reader.readByte()
                if (++headers > MMS_MAX_HEADERS) throw MmsPduException("too many headers")
                when (field) {
                    HEADER_TRANSACTION_ID -> transactionId = reader.readTextString()
                    HEADER_MESSAGE_ID -> messageId = reader.readTextString()
                    HEADER_SUBJECT -> subject = reader.readEncodedString()
                    HEADER_FROM -> from = reader.readEncodedString()
                    HEADER_TO -> to.add(reader.readEncodedString())
                    HEADER_DATE -> date = reader.readLongInteger()
                    HEADER_CONTENT_TYPE -> contentType = reader.readContentType()
                    HEADER_MESSAGE_CLASS -> reader.readTextString()
                    HEADER_MMS_VERSION -> reader.readShortInteger()
                    HEADER_CONTENT_LOCATION -> reader.readTextString()
                    HEADER_EXPIRY -> reader.readLongInteger()
                    HEADER_DELIVERY_REPORT,
                    HEADER_READ_REPORT,
                    HEADER_PRIORITY -> reader.readByte()
                }
            }

            val type = contentType?.type
                ?: return RetrieveParseResult.Malformed("retrieve has no content type")
            val parts = if (isMultipart(type)) {
                parseMultipart(reader)
            } else {
                val length = reader.readValueLength()
                val body = reader.readBytes(length)
                listOf(
                    MmsPart(
                        seq = 0,
                        contentType = type,
                        charset = contentType.charset,
                        text = if (type.startsWith("text/")) decodeText(body, contentType.charset) else null,
                        data = body
                    )
                )
            }
            if (reader.hasRemaining()) throw MmsPduException("trailing bytes after body")

            RetrieveParseResult.Parsed(
                RetrievedMms(
                    transactionId = transactionId,
                    messageId = messageId,
                    subject = subject,
                    from = from,
                    to = to,
                    dateMillis = date,
                    contentType = type,
                    parts = parts,
                    rawSha256 = MmsDigest.sha256(data)
                )
            )
        } catch (e: MmsPduException) {
            RetrieveParseResult.Malformed(e.message ?: "malformed retrieve")
        }
    }

    private fun parseMultipart(reader: Reader): List<MmsPart> {
        val partCount = reader.readByte()
        if (partCount <= 0) throw MmsPduException("multipart has no parts")
        if (partCount > MMS_MAX_PARTS) throw MmsPduException("too many parts: $partCount")
        val parts = ArrayList<MmsPart>(partCount)
        for (index in 0 until partCount) {
            parts.add(parsePart(reader, index))
        }
        return parts
    }

    /**
     * Part framing follows the AOSP PduParser model: one header-length byte,
     * that many bytes of part headers, then a Value-length prefixed body.
     */
    private fun parsePart(reader: Reader, seq: Int): MmsPart {
        val headerLength = reader.readByte()
        val headerEnd = reader.position + headerLength
        if (headerEnd > reader.size) throw MmsPduException("part ${seq}: header length out of range")

        var contentType: ContentTypeValue? = null
        var name: String? = null
        var charset: Int? = null
        var contentId: String? = null
        var contentLocation: String? = null

        while (reader.position < headerEnd) {
            when (val header = reader.readByte()) {
                PART_CONTENT_TYPE -> {
                    val parsed = reader.readContentType()
                    contentType = parsed
                    if (parsed.charset != null) charset = parsed.charset
                }
                PART_NAME -> name = reader.readTextString()
                PART_FILENAME -> name = reader.readTextString()
                PART_CHARSET -> charset = reader.readShortInteger()
                PART_CONTENT_ID -> contentId = reader.readTextString()
                PART_CONTENT_LOCATION -> contentLocation = reader.readTextString()
                PART_CONTENT_DISPOSITION -> reader.readTextString()
                else -> throw MmsPduException("part ${seq}: unknown header 0x%02x".format(header))
            }
        }
        if (reader.position != headerEnd) throw MmsPduException("part ${seq}: header overrun")

        val bodyLength = reader.readValueLength()
        val body = reader.readBytes(bodyLength)
        val type = contentType?.type ?: "application/octet-stream"
        return MmsPart(
            seq = seq,
            contentType = type,
            name = name,
            charset = charset,
            text = if (type.startsWith("text/")) decodeText(body, charset) else null,
            data = body,
            contentId = contentId,
            contentLocation = contentLocation
        )
    }

    private fun isMultipart(contentType: String): Boolean =
        contentType.contains("multipart", ignoreCase = true) ||
            contentType.startsWith("unknown/")

    private fun decodeText(data: ByteArray, charset: Int?): String {
        val javaCharset = when (charset) {
            3 -> Charsets.US_ASCII
            4 -> Charsets.ISO_8859_1
            106 -> Charsets.UTF_8
            else -> Charsets.UTF_8
        }
        return try {
            String(data, javaCharset)
        } catch (_: Exception) {
            String(data, Charsets.UTF_8)
        }
    }

    private data class ContentTypeValue(val type: String, val charset: Int? = null)

    private class Reader(private val data: ByteArray) {
        var position: Int = 0
            private set

        val size: Int get() = data.size

        fun hasRemaining(): Boolean = position < data.size

        fun peek(): Int {
            if (position >= data.size) throw MmsPduException("truncated value")
            return data[position].toInt() and 0xFF
        }

        fun readByte(): Int {
            if (position >= data.size) throw MmsPduException("truncated value")
            return data[position++].toInt() and 0xFF
        }

        fun readBytes(count: Int): ByteArray {
            if (count < 0 || position + count > data.size) {
                throw MmsPduException("truncated body: need $count at $position of ${data.size}")
            }
            val out = data.copyOfRange(position, position + count)
            position += count
            return out
        }

        fun readMessageType(): Int {
            if (readByte() != HEADER_MESSAGE_TYPE) throw MmsPduException("missing message type")
            return readByte()
        }

        fun readShortInteger(): Int = readByte() and 0x7F

        fun readValueLength(): Int {
            val first = readByte()
            return when {
                first <= 0x7F -> first
                first <= 0xFE -> ((first and 0x7F) shl 7) or readByte()
                else -> throw MmsPduException("invalid value length")
            }
        }

        fun readLongInteger(): Long {
            val length = readValueLength()
            if (length > 8) throw MmsPduException("long integer too large: $length")
            var value = 0L
            repeat(length) { value = (value shl 8) or readByte().toLong() }
            return value
        }

        fun readTextString(): String {
            val start = position
            while (position < data.size && data[position].toInt() != 0) position++
            if (position >= data.size) throw MmsPduException("unterminated text string")
            val text = String(data, start, position - start, Charsets.ISO_8859_1)
            position++ // terminator
            return text
        }

        fun readEncodedString(): String {
            val length = readValueLength()
            if (length < 1) throw MmsPduException("encoded string too short")
            val charset = readByte()
            val text = readTextString()
            return decode(text, charset)
        }

        fun readContentType(): ContentTypeValue {
            val first = readByte()
            val type = when {
                first <= 0x1F -> constrainedMediaType(first)
                first >= 0x80 -> wellKnownMediaType(first and 0x7F)
                else -> {
                    // Text-string whose first byte was already consumed.
                    val start = position
                    while (position < data.size && data[position].toInt() != 0) position++
                    if (position >= data.size) throw MmsPduException("unterminated content type")
                    val rest = String(data, start, position - start, Charsets.ISO_8859_1)
                    position++
                    first.toChar() + rest
                }
            }
            // Optional charset parameter: 0x81 followed by a short-integer.
            var charset: Int? = null
            if (position < data.size && data[position].toInt() and 0xFF == PARAM_CHARSET) {
                position++
                charset = readShortInteger()
            }
            return ContentTypeValue(type.lowercase(), charset)
        }

        private fun decode(text: String, charset: Int): String {
            val bytes = text.toByteArray(Charsets.ISO_8859_1)
            val javaCharset = when (charset) {
                3 -> Charsets.US_ASCII
                4 -> Charsets.ISO_8859_1
                106 -> Charsets.UTF_8
                else -> Charsets.UTF_8
            }
            return try {
                String(bytes, javaCharset)
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
    }

    private companion object {
        const val MESSAGE_TYPE_NOTIFICATION_IND = 0x82
        const val MESSAGE_TYPE_RETRIEVE_CONF = 0x84

        const val HEADER_MESSAGE_TYPE = 0x8C
        const val HEADER_TRANSACTION_ID = 0x98
        const val HEADER_MESSAGE_CLASS = 0x8A
        const val HEADER_MESSAGE_SIZE = 0x8E
        const val HEADER_EXPIRY = 0x88
        const val HEADER_CONTENT_LOCATION = 0x83
        const val HEADER_FROM = 0x89
        const val HEADER_SUBJECT = 0x96
        const val HEADER_MESSAGE_ID = 0x8B
        const val HEADER_MMS_VERSION = 0x8D
        const val HEADER_CONTENT_TYPE = 0x84
        const val HEADER_TO = 0x97
        const val HEADER_DATE = 0x85
        const val HEADER_DELIVERY_REPORT = 0x86
        const val HEADER_READ_REPORT = 0x90
        const val HEADER_PRIORITY = 0x8F

        const val PART_CONTENT_TYPE = 0x84
        const val PART_CHARSET = 0x81
        const val PART_NAME = 0x85
        const val PART_FILENAME = 0x86
        const val PART_CONTENT_LOCATION = 0x8E
        const val PART_CONTENT_DISPOSITION = 0x8F
        const val PART_CONTENT_ID = 0xC0

        const val PARAM_CHARSET = 0x81

        private val RETRIEVE_HEADERS = setOf(
            HEADER_TRANSACTION_ID,
            HEADER_MESSAGE_ID,
            HEADER_SUBJECT,
            HEADER_FROM,
            HEADER_TO,
            HEADER_DATE,
            HEADER_CONTENT_TYPE,
            HEADER_MESSAGE_CLASS,
            HEADER_MMS_VERSION,
            HEADER_CONTENT_LOCATION,
            HEADER_EXPIRY,
            HEADER_DELIVERY_REPORT,
            HEADER_READ_REPORT,
            HEADER_PRIORITY
        )

        fun isRetrieveHeader(value: Int): Boolean = value in RETRIEVE_HEADERS

        /**
         * Constrained media type: high bits select the top-level type, low
         * bits the subtype. Only the common mappings are named; anything else
         * stays a binary type instead of being guessed as text.
         */
        fun constrainedMediaType(value: Int): String {
            val type = value shr 4
            val subtype = value and 0x0F
            val top = when (type) {
                0 -> "text"
                1 -> "image"
                2 -> "audio"
                3 -> "video"
                4 -> "application"
                else -> "application"
            }
            val sub = when {
                type == 0 && subtype == 0 -> "plain"
                type == 1 && subtype == 0 -> "jpeg"
                type == 1 && subtype == 1 -> "gif"
                type == 2 -> "amr"
                else -> "octet-stream"
            }
            return "$top/$sub"
        }

        /**
         * Short-integer content types index the OMA well-known table. The
         * packet only needs multipart detection, so unknown indices stay
         * explicitly unknown rather than being mislabelled as text.
         */
        fun wellKnownMediaType(index: Int): String = when (index) {
            0x23 -> "application/vnd.wap.multipart.mixed"
            0x24 -> "application/vnd.wap.multipart.related"
            else -> "unknown/well-known-$index"
        }
    }
}

class MmsPduException(message: String) : Exception(message)
