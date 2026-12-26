package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.camera.DeviceRawCapabilities
import com.example.camera.InspectedKeyInfo
import com.example.camera.VendorTagInspector

@Composable
fun VendorInspectorScreen(
    capabilities: DeviceRawCapabilities?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onUseVendorKey: (String) -> Unit,
) {
    BackHandler(onBack = onBack)

    var query by remember { mutableStateOf("") }
    var vendorOnly by remember { mutableStateOf(false) }

    val filteredKeys = remember(capabilities, query, vendorOnly) {
        capabilities?.keys.orEmpty().filter { key ->
            val matchesFilter = !vendorOnly || key.isVendor
            val matchesQuery = query.isBlank() || key.name.contains(query, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("inspector_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Column {
                    Text(
                        text = "Device Vendor Tag Inspector",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = VendorTagInspector.apiNote(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier.testTag("inspector_refresh_button"),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Refresh keys")
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Hardware RAW summary card
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (capabilities == null) {
                        Text(
                            text = "No Camera2 device exposed in this environment.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val vendorCount = capabilities.keys.count { it.isVendor }
                        Text(
                            text = "Camera ${capabilities.cameraId} (${capabilities.lensFacingLabel}) · ${capabilities.hardwareLevelLabel}",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "RAW Cap: ${if (capabilities.supportsRawCapability) "YES" else "NO"} · RAW_SENSOR: ${capabilities.supportsRawSensor} · RAW12: ${capabilities.supportsRaw12}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (capabilities.supportsRawCapability) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Active RAW: ${capabilities.rawWidth}×${capabilities.rawHeight} · CFA: ${capabilities.cfaPatternLabel} · WL: ${capabilities.reportedWhiteLevel ?: "—"} · BL: ${capabilities.reportedBlackLevel?.joinToString(",") ?: "—"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "${capabilities.keys.size} total keys ($vendorCount vendor-specific). Tap a CaptureRequest key to inject.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                placeholder = { Text("Search vendor or AOSP keys…") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("inspector_search_input"),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !vendorOnly,
                    onClick = { vendorOnly = false },
                    label = { Text("All (${capabilities?.keys?.size ?: 0})") },
                )
                FilterChip(
                    selected = vendorOnly,
                    onClick = { vendorOnly = true },
                    label = { Text("Vendor Only (${capabilities?.keys?.count { it.isVendor } ?: 0})") },
                    modifier = Modifier.testTag("inspector_vendor_only_chip"),
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filteredKeys) { item ->
                    KeyRowCard(
                        item = item,
                        onSelect = {
                            if (item.scope == "CaptureRequest") {
                                onUseVendorKey(item.name)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun KeyRowCard(
    item: InspectedKeyInfo,
    onSelect: () -> Unit,
) {
    Surface(
        onClick = onSelect,
        enabled = item.scope == "CaptureRequest",
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (item.isVendor) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.scope,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.isVendor) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                )
                if (item.isVendor) {
                    Text(
                        text = "VENDOR",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                text = item.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.valuePreview,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
