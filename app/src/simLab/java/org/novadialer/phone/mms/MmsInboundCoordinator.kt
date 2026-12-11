package org.novadialer.phone.mms

import org.novadialer.phone.sms.ActiveSubscription
import org.novadialer.phone.sms.ContactLookup
import org.novadialer.phone.sms.ContactResolver

/**
 * Inbound WAP-push / MMS-download pipeline.
 *
 * Order is deliberate and security-relevant:
 *  1. SMS-role experiment flag and the separate MMS-lab flag must both be on;
 *  2. ROLE_SMS must currently be held (re-checked before every write/notice);
 *  3. the push is parsed strictly - malformed/unknown is an explicit failure;
 *  4. the delivered subscription must be explicit and currently active;
 *  5. MMSC config and an MMS-capable network must exist for that subscription;
 *  6. the identity is atomically reserved in the ledger (redelivery-safe);
 *  7. a bounded GET runs only for that subscription;
 *  8. the retrieve response is parsed and checked against the notification;
 *  9. one mms row + ordered parts + addr rows are written to the system
 *     provider, verified, and only then committed to the ledger;
 * 10. only after a verified commit may a saved-only alert be posted.
 *
 * Nothing is notified when persistence fails, and no default SIM, data
 * subscription or carrier MMSC is ever substituted for a missing value.
 */
class MmsInboundCoordinator(
    private val roleGate: MmsRoleGate,
    private val subscriptions: () -> List<ActiveSubscription>,
    private val config: MmsConfigSource,
    private val pushParser: MmsPushParser,
    private val downloader: MmsDownloader,
    private val retrieveParser: MmsRetrieveParser,
    private val ledger: MmsLedger,
    private val store: MmsProviderStore,
    private val contacts: ContactResolver,
    private val notifier: MmsNotifier,
    private val clock: () -> Long = System::currentTimeMillis
) {

    fun onWapPush(pushData: ByteArray, deliveredSubscriptionId: Int): MmsInboundReport {
        if (!roleGate.experimentEnabled() || !roleGate.mmsLabEnabled()) {
            return MmsInboundReport(MmsPushOutcome.DISABLED)
        }
        if (!roleGate.isRoleOwner()) {
            return MmsInboundReport(MmsPushOutcome.NOT_ROLE_OWNER)
        }

        val notification = when (val parsed = pushParser.parsePush(pushData, deliveredSubscriptionId)) {
            is PushParseResult.Malformed ->
                return MmsInboundReport(MmsPushOutcome.MALFORMED_PUSH, reason = parsed.reason)
            is PushParseResult.Parsed -> parsed.notification
        }

        val subscription = when (
            val decision = MmsSubscriptionGate.validate(subscriptions(), deliveredSubscriptionId)
        ) {
            is MmsSubscriptionDecision.Invalid ->
                return MmsInboundReport(MmsPushOutcome.PENDING_NO_SUB, reason = decision.reason)
            is MmsSubscriptionDecision.Valid -> decision.subscription
        }

        val location = notification.contentLocation?.trim().orEmpty()
        if (location.isEmpty() || config.mmscFor(subscription.subscriptionId).isNullOrBlank()) {
            return MmsInboundReport(MmsPushOutcome.PENDING_NO_MMSC)
        }
        if (!config.hasMmsNetwork(subscription.subscriptionId)) {
            return MmsInboundReport(MmsPushOutcome.PENDING_NO_NET)
        }

        val identity = MmsIdentity.inbound(
            subscriptionId = subscription.subscriptionId,
            address = notification.from,
            messageId = notification.messageId,
            transactionId = notification.transactionId,
            contentLocation = notification.contentLocation,
            rawPushSha256 = notification.rawPushSha256
        )

        when (val reservation = ledger.reserve(identity)) {
            is MmsReservation.Duplicate -> return MmsInboundReport(
                outcome = MmsPushOutcome.DUPLICATE,
                identity = identity,
                mmsRowId = reservation.row.mmsRowId.takeIf { it >= 0 },
                threadId = reservation.row.threadId,
                duplicates = 1
            )
            is MmsReservation.InProgress -> return MmsInboundReport(
                outcome = MmsPushOutcome.IN_PROGRESS,
                identity = identity
            )
            is MmsReservation.Reserved -> Unit
        }

        val maxBytes = config.maxMessageSize(subscription.subscriptionId)
            .coerceAtMost(MMS_MAX_RETRIEVE_BYTES)
            .coerceAtLeast(1L)
        val payload = when (
            val fetched = downloader.download(location, subscription.subscriptionId, maxBytes)
        ) {
            is MmsFetchResult.Failed -> {
                ledger.markFailed(identity, fetched.reason)
                return MmsInboundReport(
                    outcome = if (fetched.retryable) MmsPushOutcome.RETRYABLE else MmsPushOutcome.DOWNLOAD_FAILED,
                    identity = identity,
                    reason = fetched.reason
                )
            }
            is MmsFetchResult.Fetched -> fetched.bytes
        }

        val retrieved = when (val parsed = retrieveParser.parseRetrieve(payload)) {
            is RetrieveParseResult.Malformed -> {
                ledger.markFailed(identity, parsed.reason)
                return MmsInboundReport(
                    outcome = MmsPushOutcome.MALFORMED_RETRIEVE,
                    identity = identity,
                    reason = parsed.reason
                )
            }
            is RetrieveParseResult.Parsed -> parsed.message
        }

        if (notification.messageId != null &&
            retrieved.messageId != null &&
            notification.messageId != retrieved.messageId
        ) {
            val reason = "message id mismatch: push=${notification.messageId} retrieve=${retrieved.messageId}"
            ledger.markFailed(identity, reason)
            return MmsInboundReport(MmsPushOutcome.MISMATCH, identity = identity, reason = reason)
        }

        val sender = MmsIdentity.normalizeAddress(retrieved.from)
        if (sender.isEmpty() || retrieved.parts.isEmpty()) {
            val reason = if (sender.isEmpty()) "retrieve has no sender" else "retrieve has no parts"
            ledger.markFailed(identity, reason)
            return MmsInboundReport(MmsPushOutcome.MALFORMED_RETRIEVE, identity = identity, reason = reason)
        }

        val threadId = try {
            store.threadIdFor(sender)
        } catch (_: SecurityException) {
            ledger.markFailed(identity, "thread lookup permission denied")
            return MmsInboundReport(MmsPushOutcome.PERMISSION_DENIED, identity = identity)
        } catch (e: Exception) {
            ledger.markFailed(identity, "thread lookup failed: ${e.javaClass.simpleName}")
            return MmsInboundReport(MmsPushOutcome.PROVIDER_ERROR, identity = identity)
        }

        // MMS Date is seconds since epoch; the provider also stores seconds.
        // Keep the coordinator in milliseconds and convert back at the store.
        val dateMillis = retrieved.dateMillis?.let { it * 1000 } ?: clock()

        // Crash after the provider insert but before the ledger commit: adopt
        // the orphan instead of writing a second row.
        if (retrieved.messageId != null) {
            val orphan = try {
                store.findOrphan(retrieved.messageId, dateMillis, threadId, subscription.subscriptionId)
            } catch (_: SecurityException) {
                ledger.markFailed(identity, "orphan lookup permission denied")
                return MmsInboundReport(MmsPushOutcome.PERMISSION_DENIED, identity = identity)
            } catch (e: Exception) {
                ledger.markFailed(identity, "orphan lookup failed: ${e.javaClass.simpleName}")
                return MmsInboundReport(MmsPushOutcome.PROVIDER_ERROR, identity = identity)
            }
            if (orphan != null) {
                ledger.commit(identity, orphan, retrieved.messageId, threadId)
                return MmsInboundReport(
                    outcome = MmsPushOutcome.DUPLICATE,
                    identity = identity,
                    mmsRowId = orphan,
                    threadId = threadId,
                    duplicates = 1
                )
            }
        }

        // Role may have been lost during download/parsing.
        if (!roleGate.isRoleOwner()) {
            ledger.markFailed(identity, "role lost before provider write")
            return MmsInboundReport(MmsPushOutcome.NOT_ROLE_OWNER, identity = identity)
        }

        val row = MmsRow(
            threadId = threadId,
            dateMillis = dateMillis,
            dateSentMillis = dateMillis,
            messageBox = MMS_MESSAGE_BOX_INBOX,
            subscriptionId = subscription.subscriptionId,
            messageType = MMS_MESSAGE_TYPE_RETRIEVE_CONF,
            contentType = retrieved.contentType,
            messageId = retrieved.messageId,
            transactionId = retrieved.transactionId ?: notification.transactionId,
            subject = retrieved.subject ?: notification.subject,
            messageSize = payload.size.toLong(),
            read = 0,
            seen = 0
        )

        val mmsRowId = try {
            store.insertMessage(row)
        } catch (_: SecurityException) {
            ledger.markFailed(identity, "mms insert permission denied")
            return MmsInboundReport(MmsPushOutcome.PERMISSION_DENIED, identity = identity)
        } catch (e: Exception) {
            ledger.markFailed(identity, "mms insert failed: ${e.javaClass.simpleName}")
            return MmsInboundReport(MmsPushOutcome.PROVIDER_ERROR, identity = identity)
        }

        // Only a real provider row id may proceed: parts/addr/verify, the
        // ledger commit, and any mark-read action all key off this id.
        // A non-positive id follows the insert-failure path (nothing
        // notified, nothing committed), mirroring the SMS store validation.
        if (mmsRowId <= 0) {
            ledger.markFailed(identity, "mms insert returned invalid row id: $mmsRowId")
            return MmsInboundReport(MmsPushOutcome.PROVIDER_ERROR, identity = identity)
        }

        try {
            retrieved.parts.sortedBy { it.seq }.forEach { part ->
                store.insertPart(mmsRowId, part)
            }
            MmsAddress(sender, MMS_ADDR_TYPE_FROM).let { store.insertAddress(mmsRowId, it) }
            retrieved.to.forEach { address ->
                val normalized = MmsIdentity.normalizeAddress(address)
                if (normalized.isNotEmpty()) {
                    store.insertAddress(mmsRowId, MmsAddress(normalized, MMS_ADDR_TYPE_TO))
                }
            }
            if (!store.verify(mmsRowId, retrieved.parts)) {
                throw MmsPduException("persisted MMS failed verification")
            }
        } catch (_: SecurityException) {
            bestEffortDelete(mmsRowId)
            ledger.markFailed(identity, "provider write permission denied")
            return MmsInboundReport(MmsPushOutcome.PERMISSION_DENIED, identity = identity)
        } catch (e: Exception) {
            bestEffortDelete(mmsRowId)
            ledger.markFailed(identity, "provider write failed: ${e.javaClass.simpleName}")
            return MmsInboundReport(MmsPushOutcome.PROVIDER_ERROR, identity = identity)
        }

        ledger.commit(identity, mmsRowId, retrieved.messageId, threadId)

        val stored = StoredMms(
            mmsRowId = mmsRowId,
            threadId = threadId,
            address = sender,
            subject = row.subject,
            textPreview = retrieved.textPreview,
            timestampMillis = dateMillis
        )

        // Saved-only alert: role, fresh contact lookup, permission/channel.
        if (!roleGate.isRoleOwner()) {
            return MmsInboundReport(
                MmsPushOutcome.STORED,
                identity = identity,
                mmsRowId = mmsRowId,
                threadId = threadId,
                stored = 1
            )
        }
        val contact = try {
            contacts.lookup(sender)
        } catch (_: SecurityException) {
            ContactLookup.PERMISSION_DENIED
        } catch (_: Exception) {
            ContactLookup.PROVIDER_ERROR
        }
        if (contact != ContactLookup.KNOWN || !notifier.canAlert()) {
            return MmsInboundReport(
                MmsPushOutcome.STORED,
                identity = identity,
                mmsRowId = mmsRowId,
                threadId = threadId,
                stored = 1
            )
        }
        val alerted = if (notifier.post(stored)) 1 else 0
        return MmsInboundReport(
            outcome = if (alerted == 1) MmsPushOutcome.NOTIFIED else MmsPushOutcome.STORED,
            identity = identity,
            mmsRowId = mmsRowId,
            threadId = threadId,
            stored = 1,
            alerted = alerted
        )
    }

    private fun bestEffortDelete(mmsRowId: Long) {
        try {
            store.deleteMessage(mmsRowId)
        } catch (_: Exception) {
            // Compensation is best effort; the ledger stays FAILED so a
            // reconciliation can adopt or delete the orphan later.
        }
    }
}
