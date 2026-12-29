package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NightsStay
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.camera.VendorTagInspector
import com.example.data.EvStepOptions
import com.example.data.FrameCountOptions
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.VendorTagType
import com.example.data.WhiteLevelPreset

@Composable
fun SettingsScreen(
    settings: SensorSettings,
    activeDcpName: String,
    activeLutName: String,
    onBack: () -> Unit,
    onSaveVendorTag: (Boolean, String, VendorTagType, String) -> Unit,
    onSaveBlackLevel: (OverrideMode, Int, Int, Int, Int) -> Unit,
    onSaveWhiteLevel: (OverrideMode, Int) -> Unit,
    onSetFrameCount: (Int) -> Unit,
    onSetEvStep: (Float) -> Unit,
    onSetDeghostThreshold: (Float) -> Unit,
    onPickDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onInspectVendorKeys: () -> Unit,
    nightModelReady: Boolean,
    nightDownloadProgress: Float?,
    nightDownloadLabel: String,
    onToggleNightMode: (Boolean) -> Unit,
    onDownloadNightModel: () -> Unit,
    onCancelNightDownload: () -> Unit,
    onImportNightModel: () -> Unit,
    onRemoveNightModel: () -> Unit,
) {
    BackHandler(onBack = onBack)

    var tagName by remember(settings.customVendorTagName) { mutableStateOf(settings.customVendorTagName) }
    var tagValue by remember(settings.customVendorTagValue) { mutableStateOf(settings.customVendorTagValue) }
    var blR by remember(settings.blackLevelR) { mutableStateOf(settings.blackLevelR.toString()) }
    var blGr by remember(settings.blackLevelGr) { mutableStateOf(settings.blackLevelGr.toString()) }
    var blGb by remember(settings.blackLevelGb) { mutableStateOf(settings.blackLevelGb.toString()) }
    var blB by remember(settings.blackLevelB) { mutableStateOf(settings.blackLevelB.toString()) }
    var customWhite by remember(settings.whiteLevel) { mutableStateOf(settings.whiteLevel.toString()) }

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
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("settings_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Column {
                Text(
                    text = "Sensor & Vendor Settings",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Overrides persist via Jetpack DataStore",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Custom Vendor Tag Override Section
            SettingsCard(
                title = "Custom Camera2 Vendor Tag",
                subtitle = "Inject vendor CaptureRequest.Key into preview & RAW burst requests",
                icon = { Icon(Icons.Outlined.Code, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Enable Custom Vendor Tag",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Switch(
                        checked = settings.customVendorTagEnabled,
                        onCheckedChange = { enabled ->
                            onSaveVendorTag(enabled, tagName, settings.customVendorTagType, tagValue)
                        },
                        modifier = Modifier.testTag("vendor_tag_toggle"),
                    )
                }

                OutlinedTextField(
                    value = tagName,
                    onValueChange = {
                        tagName = it
                        onSaveVendorTag(settings.customVendorTagEnabled, it, settings.customVendorTagType, tagValue)
                    },
                    label = { Text("Vendor Tag Key Name") },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vendor_tag_name_input"),
                )

                // Quick Qualcomm / MediaTek / Xiaomi presets
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    VendorTagInspector.suggestedVendorPresets.forEach { preset ->
                        FilterChip(
                            selected = tagName == preset,
                            onClick = {
                                tagName = preset
                                onSaveVendorTag(settings.customVendorTagEnabled, preset, settings.customVendorTagType, tagValue)
                            },
                            label = { Text(preset.substringAfterLast('.'), style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }

                Text(
                    text = "DATA TYPE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VendorTagType.entries.forEach { type ->
                        FilterChip(
                            selected = settings.customVendorTagType == type,
                            onClick = {
                                onSaveVendorTag(settings.customVendorTagEnabled, tagName, type, tagValue)
                            },
                            label = { Text(type.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier.testTag("vendor_type_${type.name.lowercase()}"),
                        )
                    }
                }

                OutlinedTextField(
                    value = tagValue,
                    onValueChange = {
                        tagValue = it
                        onSaveVendorTag(settings.customVendorTagEnabled, tagName, settings.customVendorTagType, it)
                    },
                    label = { Text("Tag Value (${settings.customVendorTagType.label})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (settings.customVendorTagType == VendorTagType.FLOAT) {
                            KeyboardType.Decimal
                        } else KeyboardType.Number,
                    ),
                    textStyle = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vendor_tag_value_input"),
                )

                Button(
                    onClick = onInspectVendorKeys,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("inspect_vendor_keys_button"),
                ) {
                    Icon(Icons.Outlined.Memory, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.inspect_vendor_keys))
                }
            }

            // 2. Manual Black Level Override [R, Gr, Gb, B]
            SettingsCard(
                title = "Black Level Override (RGGB)",
                subtitle = "Subtract exact per-channel black floor before linear HDR stacking",
                icon = { Icon(Icons.Outlined.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.secondary) },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OverrideMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.blackLevelMode == mode,
                            onClick = {
                                onSaveBlackLevel(
                                    mode,
                                    blR.toIntOrNull() ?: 256,
                                    blGr.toIntOrNull() ?: 256,
                                    blGb.toIntOrNull() ?: 256,
                                    blB.toIntOrNull() ?: 256,
                                )
                            },
                            label = { Text(if (mode == OverrideMode.AUTO) "Auto (Sensor)" else "Manual 4-Ch") },
                            modifier = Modifier.testTag("black_level_mode_${mode.name.lowercase()}"),
                        )
                    }
                }
                if (settings.blackLevelMode == OverrideMode.MANUAL) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ChannelField("R", blR, Modifier.weight(1f)) {
                            blR = it
                            onSaveBlackLevel(OverrideMode.MANUAL, it.toIntOrNull() ?: 0, blGr.toIntOrNull() ?: 0, blGb.toIntOrNull() ?: 0, blB.toIntOrNull() ?: 0)
                        }
                        ChannelField("Gr", blGr, Modifier.weight(1f)) {
                            blGr = it
                            onSaveBlackLevel(OverrideMode.MANUAL, blR.toIntOrNull() ?: 0, it.toIntOrNull() ?: 0, blGb.toIntOrNull() ?: 0, blB.toIntOrNull() ?: 0)
                        }
                        ChannelField("Gb", blGb, Modifier.weight(1f)) {
                            blGb = it
                            onSaveBlackLevel(OverrideMode.MANUAL, blR.toIntOrNull() ?: 0, blGr.toIntOrNull() ?: 0, it.toIntOrNull() ?: 0, blB.toIntOrNull() ?: 0)
                        }
                        ChannelField("B", blB, Modifier.weight(1f)) {
                            blB = it
                            onSaveBlackLevel(OverrideMode.MANUAL, blR.toIntOrNull() ?: 0, blGr.toIntOrNull() ?: 0, blGb.toIntOrNull() ?: 0, it.toIntOrNull() ?: 0)
                        }
                    }
                }
            }

            // 3. Manual White Level Override with 10/12/14-bit Presets
            SettingsCard(
                title = "White Level Override",
                subtitle = "Define exact saturation ceiling & DNG bit-depth precision",
                icon = { Icon(Icons.Outlined.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OverrideMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.whiteLevelMode == mode,
                            onClick = { onSaveWhiteLevel(mode, customWhite.toIntOrNull() ?: 4095) },
                            label = { Text(if (mode == OverrideMode.AUTO) "Auto (Sensor)" else "Manual") },
                            modifier = Modifier.testTag("white_level_mode_${mode.name.lowercase()}"),
                        )
                    }
                }

                if (settings.whiteLevelMode == OverrideMode.MANUAL) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        WhiteLevelPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = settings.whiteLevel == preset.value,
                                onClick = {
                                    customWhite = preset.value.toString()
                                    onSaveWhiteLevel(OverrideMode.MANUAL, preset.value)
                                },
                                label = { Text("${preset.label} (${preset.value})") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier.testTag("white_preset_${preset.value}"),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = customWhite,
                        onValueChange = {
                            customWhite = it
                            it.toIntOrNull()?.let { v -> onSaveWhiteLevel(OverrideMode.MANUAL, v) }
                        },
                        label = { Text("Custom White Level (255–65535)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("white_level_custom_input"),
                    )
                }
            }

            // 4. Burst Bracketing & De-ghosting
            SettingsCard(
                title = "HDR Burst & De-Ghosting",
                subtitle = "Default bracket count, EV step spacing, and motion rejection threshold",
                icon = { Icon(Icons.Outlined.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.secondary) },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FrameCountOptions.ALL.forEach { f ->
                        FilterChip(
                            selected = settings.frameCount == f,
                            onClick = { onSetFrameCount(f) },
                            label = { Text("${f}F") },
                        )
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EvStepOptions.ALL.forEach { ev ->
                        FilterChip(
                            selected = settings.evBracketStep == ev,
                            onClick = { onSetEvStep(ev) },
                            label = { Text("±${ev} EV") },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("De-Ghosting Threshold", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${"%.3f".format(settings.deghostThreshold)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Slider(
                    value = settings.deghostThreshold,
                    onValueChange = onSetDeghostThreshold,
                    valueRange = 0.02f..0.30f,
                )
            }

            // 5. Color Profiles (.dcp) & 3D LUTs (.cube)
            SettingsCard(
                title = "Color Profiles (.dcp) & LUTs (.cube)",
                subtitle = "Zero-permission Storage Access Framework loader",
                icon = { Icon(Icons.Outlined.FileOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onPickDcp,
                        modifier = Modifier.weight(1f).testTag("settings_pick_dcp_button"),
                    ) {
                        Text(if (activeDcpName.isBlank()) "Load .dcp" else "DCP: $activeDcpName", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onPickCubeLut,
                        modifier = Modifier.weight(1f).testTag("settings_pick_cube_button"),
                    ) {
                        Text(if (activeLutName.isBlank()) "Load .cube" else "LUT: $activeLutName", maxLines = 1)
                    }
                }
            }

            // 6. Night (Optional AI RAW Denoiser)
            SettingsCard(
                title = "Night",
                subtitle = "Optional tiled RawNIND AI denoiser (model_bayer.onnx · ~31.1 MB · GPL-3.0)",
                icon = { Icon(Icons.Outlined.NightsStay, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Night Mode (Export AI Denoise)",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (nightModelReady) {
                                val sizeStr = com.example.raw.NightOnnxDenoiser.formatFileSize(settings.nightModelSizeBytes)
                                "Installed: ${settings.nightModelName.ifBlank { "model_bayer.onnx" }} ($sizeStr)"
                            } else {
                                "No model imported — uses fast Mali-G610 GPU ISP"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (nightModelReady) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.nightModeEnabled,
                        onCheckedChange = onToggleNightMode,
                        modifier = Modifier.testTag("settings_night_toggle"),
                    )
                }
                if (nightDownloadProgress != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { nightDownloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = nightDownloadLabel.ifBlank { "Downloading model_bayer.onnx…" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            OutlinedButton(
                                onClick = onCancelNightDownload,
                                modifier = Modifier.testTag("settings_cancel_night_download"),
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onDownloadNightModel,
                            modifier = Modifier.weight(1f).testTag("settings_download_night_model"),
                        ) {
                            Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (nightModelReady) "Re-download" else "Download (31 MB)")
                        }
                        OutlinedButton(
                            onClick = onImportNightModel,
                            modifier = Modifier.testTag("settings_import_night_model"),
                        ) {
                            Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Import")
                        }
                    }
                    if (nightModelReady) {
                        OutlinedButton(
                            onClick = onRemoveNightModel,
                            modifier = Modifier.fillMaxWidth().testTag("settings_remove_night_model"),
                        ) {
                            Text("Remove Installed Model")
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                icon()
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            content()
        }
    }
}

@Composable
private fun ChannelField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = MaterialTheme.typography.labelMedium,
        modifier = modifier,
    )
}
