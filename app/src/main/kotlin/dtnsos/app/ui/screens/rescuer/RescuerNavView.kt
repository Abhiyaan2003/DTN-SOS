package dtnsos.app.ui.screens.rescuer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dtnsos.app.R
import dtnsos.app.ui.components.*
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnShapes
import dtnsos.app.ui.theme.DtnSpacing
import dtnsos.app.ui.theme.DtnType
import dtnsos.core.CachedRoute
import dtnsos.core.GeoMath
import dtnsos.core.LatLon
import dtnsos.core.RescuerQueueItem
import dtnsos.core.TriageLevel

@Composable
fun RescuerNavView(
    item: RescuerQueueItem,
    rescuerPos: LatLon,
    cachedRoute: CachedRoute?,
    activePackUri: String?,
    directMode: Boolean,
    onToggleDirectMode: (Boolean) -> Unit,
    onMarkRescued: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pkt = item.packet
    val victimPos = LatLon(pkt.latitudeDegrees, pkt.longitudeDegrees)
    val straightMeters = GeoMath.haversineMeters(rescuerPos, victimPos)
    val bearing = GeoMath.bearingDegrees(rescuerPos, victimPos)
    val compass = GeoMath.compassLabel(bearing)
    val isOffRoute = cachedRoute != null && cachedRoute.isOffRoute(rescuerPos)
    val nextStep = cachedRoute?.steps?.firstOrNull()
    val triageLabel = TriageLevel.fromCode(pkt.triage).name.lowercase().replaceFirstChar { it.uppercase() }

    ScreenScaffold(modifier = modifier) {
        // Header with back & Direct/Map mode toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = DtnColors.TextPrimary
                    )
                }
                Column {
                    Text(
                        text = "$triageLabel · ${pkt.headCount.toInt()} people",
                        style = DtnType.title,
                        color = DtnColors.TextPrimary
                    )
                    Text(
                        text = if (directMode) "Direct mode (offline bearing)" else "Offline route guidance",
                        style = DtnType.label,
                        color = DtnColors.TextSecondary
                    )
                }
            }

            Tag(
                text = if (directMode) stringResource(R.string.rescuer_map_mode) else stringResource(R.string.rescuer_direct_mode),
                onClick = { onToggleDirectMode(!directMode) }
            )
        }

        if (isOffRoute && !directMode) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DtnShapes.radiusMd)
                    .background(DtnColors.Warning.copy(alpha = 0.16f))
                    .border(1.dp, DtnColors.Warning, DtnShapes.radiusMd)
                    .padding(14.dp)
            ) {
                Text(
                    text = stringResource(R.string.rescuer_off_route_warning),
                    style = DtnType.label,
                    color = DtnColors.Warning
                )
            }
        }

        if (directMode) {
            // Direct mode: compass arrow + straight-line distance (zero map required)
            HeroCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "${stringResource(R.string.rescuer_straight_line_label)} distance",
                        style = DtnType.label,
                        color = DtnColors.TextSecondary
                    )
                    Text(
                        text = formatMeters(straightMeters),
                        style = DtnType.displayMd,
                        color = DtnColors.TextPrimary
                    )

                    Canvas(modifier = Modifier.size(120.dp)) {
                        drawCircle(
                            color = DtnColors.BorderStrong,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx())
                        )
                        rotate(degrees = bearing.toFloat(), pivot = center) {
                            val arrow = Path().apply {
                                moveTo(center.x, center.y - 42.dp.toPx())
                                lineTo(center.x + 18.dp.toPx(), center.y + 24.dp.toPx())
                                lineTo(center.x, center.y + 10.dp.toPx())
                                lineTo(center.x - 18.dp.toPx(), center.y + 24.dp.toPx())
                                close()
                            }
                            drawPath(arrow, color = DtnColors.Cream)
                        }
                    }

                    Text(
                        text = "Head $compass (${bearing.toInt()}°)",
                        style = DtnType.title,
                        color = DtnColors.Cream,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            // Map mode: MapLibre with local .pmtiles + cached route polyline
            PmTilesMapView(
                rescuerPos = rescuerPos,
                queueItems = listOf(item),
                activePackUri = activePackUri,
                cachedRoute = cachedRoute,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp)
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (nextStep != null) {
                        Text(
                            text = "Next turn",
                            style = DtnType.label,
                            color = DtnColors.TextSecondary
                        )
                        Text(
                            text = nextStep.instruction,
                            style = DtnType.title,
                            color = DtnColors.TextPrimary
                        )
                        Text(
                            text = "${stringResource(R.string.rescuer_route_label)}: ${formatMeters(cachedRoute.distanceMeters)} · ${stringResource(R.string.rescuer_straight_line_label)}: ${formatMeters(straightMeters)} ($compass)",
                            style = DtnType.label,
                            color = DtnColors.TextSecondary
                        )
                    } else {
                        Text(
                            text = "No cached road route — showing ${stringResource(R.string.rescuer_straight_line_label)} bearing",
                            style = DtnType.body,
                            color = DtnColors.TextSecondary
                        )
                        Text(
                            text = "${formatMeters(straightMeters)} · $compass (${bearing.toInt()}°)",
                            style = DtnType.title,
                            color = DtnColors.TextPrimary
                        )
                    }
                }
            }
        }

        PrimaryButton(
            text = stringResource(R.string.rescuer_mark_rescued),
            onClick = onMarkRescued
        )

        Spacer(Modifier.height(DtnSpacing.space8))
    }
}

