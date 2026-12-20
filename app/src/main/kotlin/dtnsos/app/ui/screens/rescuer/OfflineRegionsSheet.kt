package dtnsos.app.ui.screens.rescuer

import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dtnsos.app.R
import dtnsos.app.data.OfflineRegionEntity
import dtnsos.app.ui.components.DtnBottomSheet
import dtnsos.app.ui.components.DtnTextField
import dtnsos.app.ui.components.GhostButton
import dtnsos.app.ui.components.PrimaryButton
import dtnsos.app.ui.components.Tag
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnType
import dtnsos.core.GeoBounds
import dtnsos.core.PmTilesPackSpec

@Composable
fun OfflineRegionsSheet(
    catalog: List<PmTilesPackSpec>,
    downloaded: List<OfflineRegionEntity>,
    downloadProgressPct: Int?,
    downloadError: String?,
    onDownloadPack: (PmTilesPackSpec) -> Unit,
    onDeletePack: (String) -> Unit,
    onDismiss: () -> Unit
) {
    DtnBottomSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.rescuer_download_area),
            style = DtnType.title,
            color = DtnColors.TextPrimary
        )
        Text(
            text = "Pre-built regional .pmtiles packs stored locally on this phone for offline MapLibre rendering.",
            style = DtnType.label,
            color = DtnColors.TextSecondary
        )

        if (downloadProgressPct != null) {
            LinearProgressIndicator(
                progress = { downloadProgressPct / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = DtnColors.Cream,
                trackColor = DtnColors.Surface3
            )
        }
        if (downloadError != null) {
            Text(text = downloadError, style = DtnType.label, color = DtnColors.Negative)
        }

        var customUrl by remember { mutableStateOf("") }
        DtnTextField(
            value = customUrl,
            onValueChange = { customUrl = it },
            placeholder = "Paste .pmtiles pack URL (https://…)"
        )
        PrimaryButton(
            text = "Download .pmtiles pack",
            onClick = {
                val trimmed = customUrl.trim()
                if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                    val id = "region-" + (trimmed.hashCode() and 0x7FFFFFFF)
                    onDownloadPack(
                        PmTilesPackSpec(
                            id = id,
                            name = trimmed.substringAfterLast('/').ifBlank { "Custom PMTiles" },
                            bounds = GeoBounds(-85.0, -180.0, 85.0, 180.0),
                            minZoom = 0,
                            maxZoom = 15,
                            estimatedSizeBytes = 0L,
                            downloadUrl = trimmed
                        )
                    )
                }
            },
            enabled = customUrl.trim().startsWith("http://") || customUrl.trim().startsWith("https://")
        )

        val downloadedById = downloaded.associateBy { it.regionId }

        for (existing in downloaded) {
            val sizeMb = "%.1f MB".format(existing.sizeBytes / (1024.0 * 1024.0))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = existing.name,
                        style = DtnType.bodyStrong,
                        color = DtnColors.TextPrimary
                    )
                    Text(
                        text = "${existing.status} · $sizeMb",
                        style = DtnType.label,
                        color = DtnColors.TextSecondary
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (existing.status == "READY") Tag(text = "Ready")
                    GhostButton(
                        text = "Delete",
                        onClick = { onDeletePack(existing.regionId) },
                        modifier = Modifier.width(96.dp)
                    )
                }
            }
        }

        for (pack in catalog) {
            val existing = downloadedById[pack.id]
            val sizeMb = "%.1f MB".format(pack.estimatedSizeBytes / (1024.0 * 1024.0))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pack.name,
                        style = DtnType.bodyStrong,
                        color = DtnColors.TextPrimary
                    )
                    Text(
                        text = "Zoom ${pack.minZoom}–${pack.maxZoom} · $sizeMb",
                        style = DtnType.label,
                        color = DtnColors.TextSecondary
                    )
                }
                if (existing != null && existing.status == "READY") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Tag(text = "Ready")
                        GhostButton(
                            text = "Delete",
                            onClick = { onDeletePack(existing.regionId) },
                            modifier = Modifier.width(96.dp)
                        )
                    }
                } else {
                    PrimaryButton(
                        text = "Get",
                        onClick = { onDownloadPack(pack) },
                        modifier = Modifier.width(88.dp)
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.rescuer_attribution),
            style = DtnType.caption,
            color = DtnColors.TextSecondary
        )

        GhostButton(
            text = stringResource(R.string.action_done),
            onClick = onDismiss
        )
    }
}

