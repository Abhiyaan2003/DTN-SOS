package dtnsos.app.ui.screens.rescuer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dtnsos.app.R
import dtnsos.app.ui.components.*
import dtnsos.app.ui.model.Capability
import dtnsos.app.ui.model.GatewayStatsUi
import dtnsos.app.ui.model.Role
import dtnsos.app.ui.model.Severity
import dtnsos.app.ui.screens.home.GatewayContent
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnType
import dtnsos.core.*

@Composable
fun RescuerScreen(
    rescuerState: RescuerUiState,
    gatewayStats: GatewayStatsUi?,
    onToggleStationMode: (Boolean) -> Unit,
    onRadiusChange: (Double) -> Unit,
    onSortChange: (RescuerSortMode) -> Unit,
    onSelectPacket: (String) -> Unit,
    onOpenRegionsSheet: () -> Unit,
    modifier: Modifier = Modifier
) {
    ScreenScaffold(modifier = modifier) {
        TopBar(
            role = Role.GATEWAY,
            listening = true,
            hasActiveSos = false,
            capability = Capability.FULL,
            screenTitle = if (rescuerState.stationMode) stringResource(R.string.rescuer_station_title) else null
        )

        // Rescuer vs Station toggle (FR-16)
        SegmentedControl(
            options = listOf(
                SegmentOption(false, stringResource(R.string.rescuer_mode_rescuer)),
                SegmentOption(true, stringResource(R.string.rescuer_mode_station))
            ),
            selected = rescuerState.stationMode,
            onSelect = onToggleStationMode,
            modifier = Modifier.fillMaxWidth()
        )

        if (rescuerState.stationMode && gatewayStats != null) {
            GatewayContent(gateway = gatewayStats)
        } else {
            // Unauthenticated demo notice (OI-7)
            Text(
                text = stringResource(R.string.rescuer_unauthenticated_note),
                style = DtnType.caption,
                color = DtnColors.TextSecondary
            )

            // Map centered on rescuer GPS with SOS markers & offline PMTiles support
            PmTilesMapView(
                rescuerPos = rescuerState.rescuerPos,
                queueItems = rescuerState.queue,
                activePackUri = rescuerState.activePackUri,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GhostButton(
                    text = stringResource(R.string.rescuer_download_area),
                    onClick = onOpenRegionsSheet,
                    modifier = Modifier.weight(1f)
                )
                Tag(
                    text = if (rescuerState.sortMode == RescuerSortMode.PRIORITY_THEN_DISTANCE)
                        stringResource(R.string.rescuer_sort_priority)
                    else
                        stringResource(R.string.rescuer_sort_distance),
                    onClick = {
                        val next = if (rescuerState.sortMode == RescuerSortMode.PRIORITY_THEN_DISTANCE)
                            RescuerSortMode.DISTANCE_ONLY
                        else
                            RescuerSortMode.PRIORITY_THEN_DISTANCE
                        onSortChange(next)
                    }
                )
            }

            // Radius filter chips (FR-17)
            ChipRow(
                options = listOf(
                    ChipOption(2.0, "2 km"),
                    ChipOption(5.0, "5 km"),
                    ChipOption(10.0, "10 km"),
                    ChipOption(10_000.0, "All")
                ),
                selected = rescuerState.radiusKm,
                onSelect = onRadiusChange
            )

            // SOS Queue
            if (rescuerState.queue.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.rescuer_queue_empty),
                            style = DtnType.title,
                            color = DtnColors.TextPrimary
                        )
                        Text(
                            text = stringResource(R.string.rescuer_queue_empty_sub),
                            style = DtnType.label,
                            color = DtnColors.TextSecondary
                        )
                    }
                }
            } else {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "SOS queue (${rescuerState.queue.size})",
                            style = DtnType.title,
                            color = DtnColors.TextPrimary
                        )
                        for (item in rescuerState.queue) {
                            RescuerQueueRow(
                                item = item,
                                onClick = { onSelectPacket(item.packet.packetIdHex()) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RescuerQueueRow(
    item: RescuerQueueItem,
    onClick: () -> Unit
) {
    val pkt = item.packet
    val triage = TriageLevel.fromCode(pkt.triage)
    val severity = when (triage) {
        TriageLevel.CRITICAL, TriageLevel.TRAPPED -> Severity.HIGH
        TriageLevel.INJURED -> Severity.MEDIUM
        TriageLevel.SUPPLIES -> Severity.LOW
    }
    val triageLabel = triage.name.lowercase().replaceFirstChar { it.uppercase() }
    val peopleLabel = if (pkt.headCount.toInt() == 1) "1 person" else "${pkt.headCount.toInt()} people"
    val compass = GeoMath.compassLabel(item.bearingDegrees)
    val distLabel = formatMeters(item.straightLineMeters)
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .pressScale(interactionSource)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SeverityBadge(severity = severity)

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$triageLabel · $peopleLabel",
                style = DtnType.bodyStrong,
                color = DtnColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "Straight-line $distLabel $compass · ${item.task.lastRssi} dBm",
                style = DtnType.label,
                color = DtnColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Tag(
            text = item.task.status.name,
            variant = if (item.task.status == RescueStatus.STALE) TagVariant.WARNING else TagVariant.DEFAULT
        )
    }
}

