package org.novadialer.phone.sms

import java.security.MessageDigest

/**
 * Aggregates the parts of one SMS_DELIVER into one inbox entry.
 *
 * The platform has already grouped and sequence-ordered the PDUs, so this
 * class preserves the given order. It validates that every part parsed to a
 * non-empty body with a consistent sender and subscription before anything
 * may be persisted.
 *
 * Identity rule: SHA-256 over address, timestamp, subscription and the sorted
 * digests of the raw PDUs. A network redelivery repeats the same PDUs (same
 * identity). Two independent messages keep distinct PDU digests even when the
 * body text is identical, so equal bodies are never collapsed.
 */
object MultipartAssembler {

    fun assemble(parts: List<InboundSmsPart>): AssemblyResult {
        if (parts.isEmpty()) return AssemblyResult.Invalid("no parts")

        val sender = parts.first().originatingAddress?.trim().orEmpty()
        if (sender.isEmpty()) return AssemblyResult.Invalid("missing sender")
        val subscriptionId = parts.first().subscriptionId

        parts.forEachIndexed { index, part ->
            val position = index + 1
            if (part.body.isEmpty()) return AssemblyResult.Invalid("empty body at part $position")
            if (part.originatingAddress?.trim().orEmpty() != sender) {
                return AssemblyResult.Invalid("inconsistent sender at part $position")
            }
            if (part.subscriptionId != subscriptionId) {
                return AssemblyResult.Invalid("inconsistent subscription at part $position")
            }
        }

        val timestamp = parts.minOf { it.timestampMillis }
        return AssemblyResult.Complete(
            AssembledSms(
                address = sender,
                body = parts.joinToString(separator = "") { it.body },
                timestampMillis = timestamp,
                subscriptionId = subscriptionId,
                partCount = parts.size,
                deliveryId = deliveryId(sender, timestamp, subscriptionId, parts.map { it.pduSha256 })
            )
        )
    }

    fun deliveryId(
        address: String,
        timestampMillis: Long,
        subscriptionId: Int,
        pduDigests: List<String>
    ): String {
        val material = buildString {
            append(address).append('\u0000')
            append(timestampMillis).append('\u0000')
            append(subscriptionId).append('\u0000')
            pduDigests.sorted().forEach { append(it).append('\u0001') }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { "%02x".format(it) }
    }
}
