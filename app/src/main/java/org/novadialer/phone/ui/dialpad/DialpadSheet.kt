package org.novadialer.phone.ui.dialpad

import android.media.AudioManager
import android.media.ToneGenerator
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.novadialer.phone.R
import org.novadialer.phone.model.AvailableLinesSnapshot
import org.novadialer.phone.model.CallLineId
import org.novadialer.phone.model.DeviceContact
import org.novadialer.phone.model.RegistrationState
import org.novadialer.phone.routing.CallRouter
import org.novadialer.phone.routing.EmergencyNumberDetector

private data class DialKey(val digit: String, val letters: String, val tone: Int)

private val DIAL_ROWS = listOf(
    listOf(
        DialKey("1", "", ToneGenerator.TONE_DTMF_1),
        DialKey("2", "ABC", ToneGenerator.TONE_DTMF_2),
        DialKey("3", "DEF", ToneGenerator.TONE_DTMF_3)
    ),
    listOf(
        DialKey("4", "GHI", ToneGenerator.TONE_DTMF_4),
        DialKey("5", "JKL", ToneGenerator.TONE_DTMF_5),
        DialKey("6", "MNO", ToneGenerator.TONE_DTMF_6)
    ),
    listOf(
        DialKey("7", "PQRS", ToneGenerator.TONE_DTMF_7),
        DialKey("8", "TUV", ToneGenerator.TONE_DTMF_8),
        DialKey("9", "WXYZ", ToneGenerator.TONE_DTMF_9)
    ),
    listOf(
        DialKey("*", "", ToneGenerator.TONE_DTMF_S),
        DialKey("0", "+", ToneGenerator.TONE_DTMF_0),
        DialKey("#", "", ToneGenerator.TONE_DTMF_P)
    )
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DialpadSheet(
    initialNumber: String = "",
    lines: AvailableLinesSnapshot,
    selectedLineId: CallLineId?,
    forceEmergencyViaSim: Boolean,
    emergencyDetector: EmergencyNumberDetector,
    contacts: List<DeviceContact>,
    onSelectLine: (CallLineId) -> Unit,
    onCall: (number: String, lineId: CallLineId?, displayName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var number by remember(initialNumber) { mutableStateOf(initialNumber) }
    var showLineMenu by remember { mutableStateOf(false) }
    val view = LocalView.current

    val toneGen = remember {
        runCatching { ToneGenerator(AudioManager.STREAM_DTMF, 65) }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { toneGen?.release() } }
    }

    val enabledSips = lines.enabledSips
    val selectedSim = (selectedLineId as? CallLineId.Sim)?.let { lines.findSim(it) }
    val selectedSip = (selectedLineId as? CallLineId.Sip)?.let { id ->
        enabledSips.firstOrNull { it.id == id }
    }
    val hasValidSelectedLine = selectedSim != null || selectedSip != null

    val currentLineLabel = when {
        selectedSim != null -> selectedSim.effectiveLabel
        selectedSip != null -> selectedSip.effectiveLabel
        else -> stringResource(R.string.select_line)
    }

    val emergencyCandidate = CallRouter.extractEmergencyCandidate(number)
    val isEmergencyNumber = emergencyCandidate.isNotEmpty() &&
        emergencyDetector.isEmergencyNumber(emergencyCandidate)
    val showEmergencyOverrideNotice = isEmergencyNumber && forceEmergencyViaSim && selectedSip != null

    // Fast T9 / digits suggestion using pre-indexed fields (zero allocations per contact)
    val quickMatches = remember(number, contacts) {
        val digits = number.filter { it in '0'..'9' }
        if (digits.length < 2) emptyList()
        else buildList(2) {
            for (c in contacts) {
                if (c.digitsOnly.contains(digits) || c.t9Name.contains(digits)) {
                    add(c)
                    if (size == 2) break
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Unified SIM + SIP Line Selector Pill (from user's design)
            Box {
                val pillContainerColor = when {
                    !hasValidSelectedLine -> MaterialTheme.colorScheme.errorContainer
                    selectedSim != null -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val pillContentColor = when {
                    !hasValidSelectedLine -> MaterialTheme.colorScheme.onErrorContainer
                    selectedSim != null -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                }

                Surface(
                    shape = CircleShape,
                    color = pillContainerColor,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { showLineMenu = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when {
                            selectedSim != null -> {
                                Icon(
                                    Icons.Rounded.SimCard,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = pillContentColor
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            selectedSip != null -> {
                                val dotColor = when (selectedSip.registrationState) {
                                    RegistrationState.REGISTERED -> Color(0xFF34A853)
                                    RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                                    RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                                    RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                                }
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                        }
                        Text(
                            text = currentLineLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = pillContentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = pillContentColor
                        )
                    }
                }

                DropdownMenu(
                    expanded = showLineMenu,
                    onDismissRequest = { showLineMenu = false }
                ) {
                    if (lines.sims.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.section_sim_cards),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                        lines.sims.forEach { sim ->
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        Icons.Rounded.SimCard,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                text = {
                                    Column {
                                        Text(sim.effectiveLabel, fontWeight = FontWeight.Medium)
                                        val sub = listOfNotNull(
                                            sim.systemLabel.takeIf { it != sim.effectiveLabel && it.isNotBlank() },
                                            sim.phoneNumber.takeIf { it.isNotBlank() }
                                        ).joinToString(" • ")
                                        if (sub.isNotBlank()) {
                                            Text(
                                                sub,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    onSelectLine(sim.id)
                                    showLineMenu = false
                                }
                            )
                        }
                    }

                    if (lines.sims.isNotEmpty() && enabledSips.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }

                    if (enabledSips.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.section_sip_accounts),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                        enabledSips.forEach { sip ->
                            val dotColor = when (sip.registrationState) {
                                RegistrationState.REGISTERED -> Color(0xFF34A853)
                                RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                                RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                                RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                            }
                            DropdownMenuItem(
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                },
                                text = {
                                    Column {
                                        Text(sip.effectiveLabel, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${sip.username}@${sip.domain} • ${stringResource(sip.registrationState.labelRes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    onSelectLine(sip.id)
                                    showLineMenu = false
                                }
                            )
                        }
                    }

                    if (lines.sims.isEmpty() && enabledSips.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.no_lines_available)) },
                            onClick = { showLineMenu = false }
                        )
                    }
                }
            }

            if (showEmergencyOverrideNotice) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.emergency_override_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            // Compact T9 suggestion strip
            if (quickMatches.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    quickMatches.forEach { contact ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { number = contact.number }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = contact.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = contact.number,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Number display & 3x4 T9 Keypad forced LTR so phone digits and 1-2-3 never reverse in RTL locales
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Balancing spacer keeps dialed digits dead-center when backspace button appears
                    if (number.isNotEmpty()) {
                        Spacer(Modifier.width(48.dp))
                    }
                    Text(
                        text = number.ifEmpty { stringResource(R.string.enter_number) },
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontSize = if (number.length > 12) 24.sp else 32.sp,
                            fontWeight = FontWeight.Normal,
                            textDirection = TextDirection.Ltr
                        ),
                        color = if (number.isEmpty()) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (number.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        number = number.dropLast(1)
                                    },
                                    onLongClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        number = ""
                                    }
                                )
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Backspace,
                                contentDescription = stringResource(R.string.backspace),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Responsive 3x4 T9 Keypad
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    DIAL_ROWS.forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            row.forEach { key ->
                                Surface(
                                    shape = RoundedCornerShape(28.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(60.dp)
                                        .clip(RoundedCornerShape(28.dp))
                                        .combinedClickable(
                                            onClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                                runCatching { toneGen?.startTone(key.tone, 90) }
                                                number += key.digit
                                            },
                                            onLongClick = {
                                                if (key.digit == "0") {
                                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                    number += "+"
                                                }
                                            }
                                        )
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = key.digit,
                                            style = MaterialTheme.typography.headlineMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (key.letters.isNotEmpty()) {
                                            Text(
                                                text = key.letters,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    letterSpacing = 1.2.sp,
                                                    fontSize = 10.sp
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))

            // Explicit Call Button showing exact target line with guaranteed Material 3 contrast
            val canPlace = number.isNotBlank() && (hasValidSelectedLine || (isEmergencyNumber && forceEmergencyViaSim))
            val callBtnColor = when {
                isEmergencyNumber && forceEmergencyViaSim -> Color(0xFFD93025)
                selectedSim != null -> Color(0xFF1E8E3E)
                selectedSip != null -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            }
            val callBtnTextColor = when {
                !canPlace -> MaterialTheme.colorScheme.onSurfaceVariant
                isEmergencyNumber && forceEmergencyViaSim -> Color.White
                selectedSim != null -> Color.White
                selectedSip != null -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }

            Button(
                onClick = {
                    val trimmed = number.trim()
                    if (trimmed.isEmpty()) return@Button
                    if (!hasValidSelectedLine && !(isEmergencyNumber && forceEmergencyViaSim)) {
                        showLineMenu = true
                        return@Button
                    }
                    val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                    onCall(trimmed, selectedLineId, matchedName)
                },
                enabled = number.isNotBlank(),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = callBtnColor,
                    contentColor = callBtnTextColor
                ),
                modifier = Modifier
                    .fillMaxWidth(0.72f)
                    .height(56.dp)
            ) {
                Icon(
                    imageVector = when {
                        selectedSim != null -> Icons.Rounded.SimCard
                        selectedSip != null -> Icons.Rounded.AlternateEmail
                        else -> Icons.Rounded.Call
                    },
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        isEmergencyNumber && forceEmergencyViaSim -> stringResource(R.string.call)
                        hasValidSelectedLine -> stringResource(R.string.call_via_line, currentLineLabel)
                        else -> stringResource(R.string.select_line)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

