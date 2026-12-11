package org.novadialer.phone.sms

/**
 * Inbound SMS-DELIVER pipeline.
 *
 * Order is deliberate and security-relevant:
 *  1. experimental build flag must be on (off by default -> no work),
 *  2. this app must currently hold ROLE_SMS (re-checked at entry),
 *  3. reject malformed deliveries explicitly - never report success silently,
 *  4. validate and aggregate all parts into one message,
 *  5. ROLE_SMS re-check, then atomic dedupe+insert (storage),
 *  6. only after a successful insert: ROLE_SMS re-check, contacts-only alert.
 *
 * Role loss at any point suppresses the remaining write and/or notice.
 */
class InboundSmsCoordinator(
    private val roleGate: SmsRoleGate,
    private val store: SmsInboxStore,
    private val contacts: ContactResolver,
    private val notifier: SmsNotifier
) {

    fun deliver(parts: List<InboundSmsPart>, malformed: Int = 0): InboundReport {
        if (!roleGate.experimentEnabled()) {
            return InboundReport(outcome = DeliverOutcome.DISABLED, malformed = malformed)
        }
        if (!roleGate.isRoleOwner()) {
            return InboundReport(outcome = DeliverOutcome.NOT_ROLE_OWNER, malformed = malformed)
        }
        if (malformed > 0) {
            return InboundReport(
                outcome = DeliverOutcome.MALFORMED,
                malformed = malformed,
                reason = "unparseable PDU part(s)"
            )
        }
        val message = when (val assembly = MultipartAssembler.assemble(parts)) {
            is AssemblyResult.Invalid -> return InboundReport(
                outcome = DeliverOutcome.MALFORMED,
                malformed = 1,
                reason = assembly.reason
            )
            is AssemblyResult.Complete -> assembly.message
        }

        // Role may have been lost between entry and the write.
        if (!roleGate.isRoleOwner()) {
            return InboundReport(outcome = DeliverOutcome.NOT_ROLE_OWNER)
        }

        val storeResult = try {
            store.insertIfNew(message)
        } catch (_: Exception) {
            // Failed persistence never alerts and is an explicit error outcome.
            return InboundReport(outcome = DeliverOutcome.PERSIST_FAILED, storeFailures = 1)
        }
        val rowId = when (storeResult) {
            is StoreResult.Duplicate ->
                return InboundReport(outcome = DeliverOutcome.PROCESSED, duplicates = 1)
            is StoreResult.Inserted -> storeResult.rowId
        }

        var alerted = 0
        // Role may have been lost between the write and the notice.
        if (roleGate.isRoleOwner() &&
            contacts.lookup(message.address) == ContactLookup.KNOWN &&
            notifier.canAlert() &&
            notifier.post(message, rowId)
        ) {
            alerted = 1
        }
        return InboundReport(outcome = DeliverOutcome.PROCESSED, stored = 1, alerted = alerted)
    }
}
