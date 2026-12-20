package dtnsos.app.ui.screens.rescuer

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dtnsos.app.R
import dtnsos.app.ui.components.*
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnType
import dtnsos.core.GeoMath
import dtnsos.core.RescueStatus
import dtnsos.core.RescuerQueueItem
import dtnsos.core.TriageLevel

@Composable
fun SosRescueDetailSheet(
    item: RescuerQueueItem,
    downloadProgressPct: Int?,
    downloadError: String?,
    offlineReady: Boolean,
    onStartRescue: () -> Unit,
    onOpenNavigation: () -> Unit,
    onMarkRescued: () -> Unit,
    onDismiss: () -> Unit
) {
    val pkt = item.packet
    val triage = TriageLevel.fromCode(pkt.triage)
    val triageLabel = triage.name.lowercase().replaceFirstChar { it.uppercase() }
    val peopleLabel = if (pkt.headCount.toInt() == 1) "1 person" else "${pkt.headCount.toInt()} people"
    val distLabel = formatMeters(item.straightLineMeters)
    val compass = GeoMath.compassLabel(item.bearingDegrees)

    DtnBottomSheet(onDismissRequest = onDismiss) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$triageLabel · $peopleLabel",
                    style = DtnType.title,
                    color = DtnColors.TextPrimary
                )
                val msg = pkt.messageText()
                if (msg.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = msg,
                        style = DtnType.body,
                        color = DtnColors.TextSecondary
                    )
                }
            }
            Tag(
                text = item.task.status.name,
                variant = if (item.task.status == RescueStatus.STALE) TagVariant.WARNING else TagVariant.DEFAULT
            )
        }

        Column {
            KeyValueRow(
                label = stringResource(R.string.rescuer_straight_line_label),
                value = "$distLabel · $compass (${item.bearingDegrees.toInt()}°)",
                showDivider = true
            )
            KeyValueRow(
                label = "Coordinates",
                value = "${"%.4f".format(pkt.latitudeDegrees)}, ${"%.4f".format(pkt.longitudeDegrees)}",
                showDivider = true
            )
            val ageSec = ((System.currentTimeMillis() / 1000L) - pkt.timestamp).coerceAtLeast(0L)
            val ageText = when {
                ageSec < 60L -> "${ageSec} s ago"
                ageSec < 3600L -> "${ageSec / 60L} min ago"
                else -> "${ageSec / 3600L} h ago"
            }
            KeyValueRow(
                label = "Coordinate age",
                value = ageText,
                showDivider = true
            )
            KeyValueRow(
                label = "Last RSSI",
                value = "${item.task.lastRssi} dBm",
                showDivider = true
            )
            KeyValueRow(
                label = stringResource(R.string.key_message_id),
                value = pkt.packetIdHex(),
                showDivider = false,
                isMonospace = true
            )
        }

        if (downloadProgressPct != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Downloading offline pack & route… $downloadProgressPct%",
                    style = DtnType.label,
                    color = DtnColors.TextSecondary
                )
                LinearProgressIndicator(
                    progress = { downloadProgressPct / 100f },
                    modifier = Modifier.fillMaxWidth(),
                    color = DtnColors.Cream,
                    trackColor = DtnColors.Surface3
                )
            }
        }

        if (offlineReady) {
            Tag(text = stringResource(R.string.rescuer_offline_ready))
        }

        if (downloadError != null) {
            Text(
                text = downloadError,
                style = DtnType.label,
                color = DtnColors.Warning
            )
        }

        if (item.task.status == RescueStatus.NEW || item.task.status == RescueStatus.STALE) {
            PrimaryButton(
                text = stringResource(R.string.rescuer_start_rescue),
                onClick = onStartRescue
            )
        } else if (item.task.status == RescueStatus.ACCEPTED) {
            PrimaryButton(
                text = stringResource(R.string.rescuer_open_nav),
                onClick = onOpenNavigation
            )
            if (downloadError != null) {
                GhostButton(
                    text = stringResource(R.string.rescuer_retry),
                    onClick = onStartRescue
                )
            }
            GhostButton(
                text = stringResource(R.string.rescuer_mark_rescued),
                onClick = onMarkRescued
            )
        }

        GhostButton(
            text = stringResource(R.string.action_done),
            onClick = onDismiss
        )
    }
}

internal fun formatMeters(meters: Double): String {
    return if (meters < 1000.0) {
        "${meters.toInt()} m"
    } else {
        "${"%.1f".format(meters / 1000.0)} km"
    }
}

