package org.novadialer.phone.sms

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.novadialer.phone.BuildConfig
import org.novadialer.phone.mms.AndroidMmsRoleGate
import org.novadialer.phone.mms.AndroidMmsTextSender
import org.novadialer.phone.mms.MmsComposeTargetParser
import org.novadialer.phone.mms.MmsQuickReplyCoordinator
import org.novadialer.phone.mms.MmsQuickReplyOutcome
import org.novadialer.phone.mms.TelephonyOutgoingMmsStore
import org.novadialer.phone.ui.theme.NovaDialerTheme

/**
 * Compose entry for sms:/smsto: and (MMS-lab only) mms:/mmsto: SENDTO/SEND.
 *
 * Gated exactly like the inbound receiver: the experimental flag must be on
 * and ROLE_SMS must be held at entry. The user must pick an active SIM
 * subscription explicitly; there is no default SIM fallback. An MMS intent on
 * a build without the MMS-lab surface is finished with an explicit error and
 * is never downgraded to SMS.
 */
class SmsComposeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val gate = AndroidSmsRoleGate(this)
        if (!gate.experimentEnabled() || !gate.isRoleOwner()) {
            finish()
            return
        }

        val data = intent?.dataString
        val bodyExtra = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (MmsComposeTargetParser.looksLikeMms(data)) {
            composeMms(data, bodyExtra)
            return
        }

        val target = SmsComposeTargetParser.parse(data = data, bodyExtra = bodyExtra)
        if (target == null) {
            finish()
            return
        }

        val subscriptions = AndroidSubscriptionSelector(this).activeSubscriptions()
        val coordinator = OutboundSmsCoordinator(
            roleGate = gate,
            store = TelephonyOutgoingSmsStore(this),
            sender = AndroidSmsSender(this)
        )
        setContent {
            NovaDialerTheme {
                SmsComposeScreen(
                    target = target,
                    subscriptions = subscriptions,
                    title = "New SMS"
                ) { subscription, body ->
                    val route = OutboundSmsRouter.route(
                        requested = OutboundTransport.SIM_SMS,
                        activeSubscriptions = subscriptions,
                        chosenSubscriptionId = subscription.subscriptionId
                    )
                    when (route) {
                        is OutboundRoute.SimSms -> {
                            val report = coordinator.send(target.copy(body = body), route.subscription)
                            when (report.outcome) {
                                SendOutcome.DISPATCHED -> "Queued on ${subscription.label}"
                                SendOutcome.DISABLED -> "The SMS experiment is disabled."
                                SendOutcome.NOT_ROLE_OWNER -> "SMS role lost; nothing was sent."
                                SendOutcome.PERSIST_FAILED ->
                                    "Could not store the message; nothing was sent."
                                SendOutcome.REJECTED -> report.reason ?: "Send rejected."
                            }
                        }
                        is OutboundRoute.Rejected -> route.reason
                        OutboundRoute.SipMessage -> "SIP messages are handled in the Messages tab"
                    }
                }
            }
        }
    }

    private fun composeMms(data: String?, bodyExtra: String?) {
        if (!BuildConfig.MMS_LAB_ENABLED) {
            Log.w(TAG, "MMS not supported in this build: $data")
            finish()
            return
        }
        val target = MmsComposeTargetParser.parse(data = data, bodyExtra = bodyExtra)
        if (target == null) {
            finish()
            return
        }
        val subscriptions = AndroidSubscriptionSelector(this).activeSubscriptions()
        val roleGate = AndroidMmsRoleGate(this)
        val coordinator = MmsQuickReplyCoordinator(
            roleGate = roleGate,
            activeSubscriptions = { subscriptions },
            store = TelephonyOutgoingMmsStore(this),
            sender = AndroidMmsTextSender(this)
        )
        setContent {
            NovaDialerTheme {
                SmsComposeScreen(
                    target = target,
                    subscriptions = subscriptions,
                    title = "New MMS"
                ) { subscription, body ->
                    val report = coordinator.send(
                        address = target.address,
                        body = body,
                        subscriptionId = subscription.subscriptionId
                    )
                    when (report.outcome) {
                        MmsQuickReplyOutcome.DISPATCHED -> "Queued on ${subscription.label}"
                        MmsQuickReplyOutcome.DISABLED -> "The MMS experiment is disabled."
                        MmsQuickReplyOutcome.NOT_ROLE_OWNER -> "SMS role lost; nothing was sent."
                        MmsQuickReplyOutcome.PERSIST_FAILED ->
                            "Could not store the message; nothing was sent."
                        MmsQuickReplyOutcome.REJECTED -> report.reason ?: "Send rejected."
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "SmsComposeActivity"
    }
}

@Composable
private fun SmsComposeScreen(
    target: ComposeTarget,
    subscriptions: List<ActiveSubscription>,
    title: String,
    send: suspend (ActiveSubscription, String) -> String
) {
    var chosenId by remember { mutableStateOf<Int?>(null) }
    var body by remember { mutableStateOf(target.body) }
    var status by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text("To: ${target.address}", style = MaterialTheme.typography.bodyMedium)
            Text("Send from SIM", style = MaterialTheme.typography.titleSmall)

            if (subscriptions.isEmpty()) {
                Text(
                    "No active SIM subscription. Insert a SIM and allow phone state access.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            subscriptions.forEach { subscription ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { chosenId = subscription.subscriptionId },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = chosenId == subscription.subscriptionId,
                        onClick = { chosenId = subscription.subscriptionId }
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(subscription.label)
                }
            }

            OutlinedTextField(
                value = body,
                onValueChange = { body = it },
                label = { Text("Message") },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            status?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Button(
                enabled = chosenId != null && body.isNotBlank() && !sending,
                onClick = {
                    val subscription = subscriptions
                        .firstOrNull { it.subscriptionId == chosenId }
                        ?: return@Button
                    sending = true
                    status = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { send(subscription, body) }
                        sending = false
                        status = result
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (sending) "Sending..." else "Send")
            }
        }
    }
}
