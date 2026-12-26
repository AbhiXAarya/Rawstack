package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ColorLens
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.color.DcpProfileParser
import com.example.data.ExportMode
import com.example.data.ToneMapperMode
import com.example.gl.HdrGlSurfaceView
import com.example.gl.HdrRenderParams
import com.example.ui.StudioUiState

@Composable
fun PreviewStudioScreen(
    state: StudioUiState,
    onBack: () -> Unit,
    onUpdateParams: ((HdrRenderParams) -> HdrRenderParams) -> Unit,
    onSelectToneMapper: (ToneMapperMode) -> Unit,
    onPickDcp: () -> Unit,
    onClearDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
    onExportUncompressed: () -> Unit,
    onExportLossless: () -> Unit,
    onLoadTestBurst: () -> Unit,
    onDismissBanner: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var activeTab by remember { mutableIntStateOf(0) }
    val stacked = state.stackedResult

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        // Top Studio Header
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
                    modifier = Modifier.testTag("studio_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Column {
                    Text(
                        text = "HDR Studio · GL ES 3.2",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (stacked != null) {
                            val badge = if (stacked.metadata.isSyntheticTestFrame) "SYNTHETIC · " else ""
                            "${badge}${stacked.width}×${stacked.height} · ${stacked.frameCount}F · ${stacked.metadata.bitDepth}-bit ${stacked.metadata.cfaName}"
                        } else {
                            "No stacked RAW frame loaded"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Quick Toolbar: Split Compare | Clipping Zebra | De-ghost Mask
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        onUpdateParams { it.copy(splitCompareEnabled = !it.splitCompareEnabled, showBeforeOnly = false) }
                    },
                    modifier = Modifier.testTag("toggle_split_compare"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Compare,
                        contentDescription = stringResource(R.string.cd_before_after),
                        tint = if (state.renderParams.splitCompareEnabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                IconButton(
                    onClick = {
                        onUpdateParams { it.copy(showClippingZebra = !it.showClippingZebra) }
                    },
                    modifier = Modifier.testTag("toggle_clipping_zebra"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = stringResource(R.string.cd_clipping),
                        tint = if (state.renderParams.showClippingZebra) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                IconButton(
                    onClick = {
                        onUpdateParams { it.copy(showDeghostOverlay = !it.showDeghostOverlay) }
                    },
                    modifier = Modifier.testTag("toggle_deghost_mask"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Grain,
                        contentDescription = stringResource(R.string.cd_deghost),
                        tint = if (state.renderParams.showDeghostOverlay) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }

        // OpenGL ES 3.2 Real-Time HDR Viewport
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.05f)
                .background(MaterialTheme.colorScheme.background),
        ) {
            if (stacked != null) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("gl_hdr_viewport"),
                    factory = { ctx ->
                        HdrGlSurfaceView(ctx).apply {
                            onSplitDragged = { pos ->
                                onUpdateParams { it.copy(splitPosition = pos) }
                            }
                            setStackedResult(stacked)
                            setDcpProfile(state.activeDcp)
                            setCubeLut(state.activeCubeLut)
                            updateParams(state.renderParams)
                        }
                    },
                    update = { view ->
                        view.updateParams(state.renderParams)
                        view.setDcpProfile(state.activeDcp)
                        view.setCubeLut(state.activeCubeLut)
                        view.setStackedResult(stacked)
                    },
                )

                // Live RGB Histogram Overlay
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .width(124.dp)
                        .height(52.dp),
                ) {
                    RgbHistogramCanvas(
                        r = stacked.histogramR,
                        g = stacked.histogramG,
                        b = stacked.histogramB,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp),
                    )
                }

                // Split Compare Labels
                if (state.renderParams.splitCompareEnabled) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.75f),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = "BEFORE (1F)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.90f),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp),
                    ) {
                        val activeName = ToneMapperMode.entries.find { it.id == state.renderParams.toneMapperId }?.shortLabel ?: "HDR"
                        Text(
                            text = "AFTER ($activeName)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            } else if (state.isProcessing) {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Text(
                        text = state.processingLabel.ifBlank { "Stacking RAW burst…" },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    LinearProgressIndicator(
                        progress = { state.processingProgress },
                        modifier = Modifier.width(220.dp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Ready for a 12-Bit RAW HDR Burst",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Button(
                        onClick = onLoadTestBurst,
                        modifier = Modifier.testTag("studio_load_test_burst"),
                    ) {
                        Text(stringResource(R.string.open_studio_sample))
                    }
                }
            }

            // Status / Error Toast Banner
            val bannerMsg = state.errorBanner ?: state.statusBanner
            if (bannerMsg != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (state.errorBanner != null) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    border = BorderStroke(
                        1.dp,
                        if (state.errorBanner != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                    ),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = bannerMsg,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.errorBanner != null) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        IconButton(onClick = onDismissBanner) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Dismiss",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

        // Control Deck Tabs: HDR | Color & LUT | Export DNG
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .weight(0.95f),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                TabRow(
                    selectedTabIndex = activeTab,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                ) {
                    Tab(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        text = { Text("HDR", style = MaterialTheme.typography.labelLarge) },
                        modifier = Modifier.testTag("studio_tab_hdr"),
                    )
                    Tab(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        text = { Text("Color / LUT", style = MaterialTheme.typography.labelLarge) },
                        modifier = Modifier.testTag("studio_tab_color"),
                    )
                    Tab(
                        selected = activeTab == 2,
                        onClick = { activeTab = 2 },
                        text = { Text("Export DNG", style = MaterialTheme.typography.labelLarge) },
                        modifier = Modifier.testTag("studio_tab_export"),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (activeTab) {
                        0 -> HdrControlsTab(
                            state = state,
                            onUpdateParams = onUpdateParams,
                        )
                        1 -> ColorAndLutTab(
                            state = state,
                            onUpdateParams = onUpdateParams,
                            onSelectToneMapper = onSelectToneMapper,
                            onPickDcp = onPickDcp,
                            onClearDcp = onClearDcp,
                            onPickCubeLut = onPickCubeLut,
                            onClearCubeLut = onClearCubeLut,
                        )
                        2 -> ExportDngTab(
                            state = state,
                            onExportUncompressed = onExportUncompressed,
                            onExportLossless = onExportLossless,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HdrControlsTab(
    state: StudioUiState,
    onUpdateParams: ((HdrRenderParams) -> HdrRenderParams) -> Unit,
) {
    val p = state.renderParams
    val stacked = state.stackedResult

    // Before / After instant toggle + Quick metrics
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = p.showBeforeOnly,
            onClick = { onUpdateParams { it.copy(showBeforeOnly = !it.showBeforeOnly, splitCompareEnabled = false) } },
            label = { Text(if (p.showBeforeOnly) "Viewing: 1F Before" else "Hold/Tap: 1F Before") },
            colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            modifier = Modifier.testTag("before_after_chip"),
        )
        if (stacked != null) {
            Spacer(Modifier.weight(1f))
            Text(
                text = "Static ${"%.0f".format(stacked.staticPixelPercent)}% · ${stacked.processingTimeMs}ms",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }

    StudioSlider(
        label = "HDR Intensity",
        valueText = "${(p.hdrIntensity * 100).toInt()}%",
        value = p.hdrIntensity,
        range = 0f..1f,
        testTag = "slider_hdr_intensity",
        onValueChange = { v -> onUpdateParams { it.copy(hdrIntensity = v) } },
    )
    StudioSlider(
        label = "Exposure Compensation",
        valueText = "${if (p.exposureEv >= 0) "+" else ""}${"%.2f".format(p.exposureEv)} EV",
        value = p.exposureEv,
        range = -3f..3f,
        testTag = "slider_exposure_ev",
        onValueChange = { v -> onUpdateParams { it.copy(exposureEv = v) } },
    )
    StudioSlider(
        label = "Shadow Lift",
        valueText = "${(p.shadowLift * 100).toInt()}%",
        value = p.shadowLift,
        range = 0f..1f,
        testTag = "slider_shadow_lift",
        onValueChange = { v -> onUpdateParams { it.copy(shadowLift = v) } },
    )
    StudioSlider(
        label = "Highlight Recovery",
        valueText = "${(p.highlightRecovery * 100).toInt()}%",
        value = p.highlightRecovery,
        range = 0f..1f,
        testTag = "slider_highlight_recovery",
        onValueChange = { v -> onUpdateParams { it.copy(highlightRecovery = v) } },
    )
}

@Composable
private fun ColorAndLutTab(
    state: StudioUiState,
    onUpdateParams: ((HdrRenderParams) -> HdrRenderParams) -> Unit,
    onSelectToneMapper: (ToneMapperMode) -> Unit,
    onPickDcp: () -> Unit,
    onClearDcp: () -> Unit,
    onPickCubeLut: () -> Unit,
    onClearCubeLut: () -> Unit,
) {
    val activeMode = ToneMapperMode.entries.find { it.id == state.renderParams.toneMapperId }
        ?: ToneMapperMode.AGX

    Text(
        text = "TONE MAPPING CURVE",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ToneMapperMode.entries.forEach { mode ->
            FilterChip(
                selected = activeMode == mode,
                onClick = { onSelectToneMapper(mode) },
                label = { Text(mode.label) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.ColorLens,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("tonemap_${mode.name.lowercase()}"),
            )
        }
    }
    Text(
        text = activeMode.description,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // Custom .dcp Camera Profile Card
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (state.activeDcp != null) MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outline,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Adobe .dcp Camera Profile",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = state.activeDcp?.let {
                            "${it.profileName} · ${DcpProfileParser.illuminantLabel(it.calibrationIlluminant1)}" +
                                if (it.profileToneCurve != null) " · ToneCurve" else ""
                        } ?: "None loaded — using sensor ColorMatrix1",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.activeDcp != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.activeDcp != null) {
                    IconButton(onClick = onClearDcp) {
                        Icon(Icons.Outlined.Close, contentDescription = "Clear DCP", modifier = Modifier.size(18.dp))
                    }
                }
                OutlinedButton(
                    onClick = onPickDcp,
                    modifier = Modifier.testTag("studio_pick_dcp_button"),
                ) {
                    Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Load .dcp")
                }
            }
            if (state.activeDcp != null) {
                StudioSlider(
                    label = "DCP Color Matrix Blend",
                    valueText = "${(state.renderParams.dcpStrength * 100).toInt()}%",
                    value = state.renderParams.dcpStrength,
                    range = 0f..1f,
                    testTag = "slider_dcp_strength",
                    onValueChange = { v -> onUpdateParams { it.copy(dcpStrength = v) } },
                )
            }
        }
    }

    // Custom .cube 3D LUT Card
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (state.activeCubeLut != null) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            else MaterialTheme.colorScheme.outline,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "3D .cube Film LUT (GL_TEXTURE_3D)",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = state.activeCubeLut?.let {
                            "${it.title} (${it.size}×${it.size}×${it.size} trilinear)"
                        } ?: "None loaded — bypass active",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.activeCubeLut != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.activeCubeLut != null) {
                    IconButton(onClick = onClearCubeLut) {
                        Icon(Icons.Outlined.Close, contentDescription = "Clear LUT", modifier = Modifier.size(18.dp))
                    }
                }
                OutlinedButton(
                    onClick = onPickCubeLut,
                    modifier = Modifier.testTag("studio_pick_cube_button"),
                ) {
                    Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Load .cube")
                }
            }
            if (state.activeCubeLut != null) {
                StudioSlider(
                    label = "LUT Mix Strength",
                    valueText = "${(state.renderParams.lutStrength * 100).toInt()}%",
                    value = state.renderParams.lutStrength,
                    range = 0f..1f,
                    testTag = "slider_lut_strength",
                    onValueChange = { v -> onUpdateParams { it.copy(lutStrength = v) } },
                )
            }
        }
    }
}

@Composable
private fun ExportDngTab(
    state: StudioUiState,
    onExportUncompressed: () -> Unit,
    onExportLossless: () -> Unit,
) {
    val stacked = state.stackedResult
    val stats = state.lj92Stats

    if (stats != null && stacked != null) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Verified,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = if (stats.isBitExact) {
                            "Mathematically Bit-Exact Verified"
                        } else {
                            "Verification Warning (max diff ${stats.maxPixelError})"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Text(
                    text = "Uncompressed: ${formatBytes(stats.rawBytes)}  →  LJ92 Lossless: ${formatBytes(stats.encodedBytes)} (${"%.1f".format(stats.compressionRatioPercent)}% smaller)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "Max pixel error: ${stats.maxPixelError} DN · WL ${stacked.metadata.whiteLevel.toInt()} · BL ${stacked.metadata.blackLevel.map { it.toInt() }} · Engine: ${stacked.engineLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.activeDcp != null) {
                    Text(
                        text = "Will embed .dcp profile: ${state.activeDcp.profileName} (ColorMatrix + ToneCurve)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }

    Button(
        onClick = onExportLossless,
        enabled = stacked != null && !state.isExporting,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .testTag("export_lossless_dng_button"),
    ) {
        if (state.isExporting) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
        } else {
            Icon(Icons.Outlined.Verified, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.export_lossless_dng))
    }

    OutlinedButton(
        onClick = onExportUncompressed,
        enabled = stacked != null && !state.isExporting,
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .testTag("export_uncompressed_dng_button"),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.export_uncompressed_dng))
    }

    state.lastExport?.let { exp ->
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                )
                Column {
                    Text(
                        text = exp.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "DCIM/RawStackHDR · ${formatBytes(exp.fileSizeBytes)} · TIFF Compression=${exp.compressionTag}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    testTag: String,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun RgbHistogramCanvas(
    r: IntArray,
    g: IntArray,
    b: IntArray,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val maxBin = maxOf(r.maxOrNull() ?: 1, g.maxOrNull() ?: 1, b.maxOrNull() ?: 1).coerceAtLeast(1)

        fun drawChannel(bins: IntArray, color: Color) {
            val path = Path()
            val stepX = w / (bins.size - 1).coerceAtLeast(1)
            path.moveTo(0f, h)
            bins.forEachIndexed { idx, v ->
                val y = h - (v.toFloat() / maxBin.toFloat()) * h
                path.lineTo(idx * stepX, y)
            }
            path.lineTo(w, h)
            path.close()
            drawPath(path, color.copy(alpha = 0.25f))
            drawPath(path, color.copy(alpha = 0.85f), style = Stroke(width = 1.dp.toPx()))
        }

        drawChannel(b, Color(0xFF38BDF8))
        drawChannel(g, Color(0xFF4ADE80))
        drawChannel(r, Color(0xFFF87171))
    }
}

private fun formatBytes(bytes: Long): String {
    val kb = bytes / 1024f
    return if (kb < 1024f) "${"%.0f".format(kb)} KB" else "${"%.2f".format(kb / 1024f)} MB"
}
