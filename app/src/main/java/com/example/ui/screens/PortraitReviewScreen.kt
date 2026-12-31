package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.BokehStyle
import com.example.gl.BokehFrameData
import com.example.gl.BokehGlSurfaceView
import com.example.gl.BokehRenderParams
import com.example.gl.BokehRenderer
import com.example.portrait.PortraitCaptureMaps

/**
 * Instant Non-Destructive Post-Capture Portrait Review.
 *
 * Uploads the source RGB frame, DA3-SMALL depth map, and high-res ML Kit selfie mask
 * to GPU textures ONCE via [BokehRenderer.submitFullFrame]. Adjusting Aperture (`f/1.4–f/16`),
 * Focus Point (tap-to-refocus), or Bokeh Style (`Circle`, `Biotar`, `Anamorphic`, `Hexagon`)
 * updates shader uniforms only and re-renders at 60 FPS with 64-tap optical quality without
 * re-running neural inference.
 */
@Composable
fun PortraitReviewScreen(
    captureMaps: PortraitCaptureMaps,
    apertureFStop: Float,
    bokehStyle: BokehStyle,
    focusPoint: Pair<Float, Float>,
    isExporting: Boolean,
    statusMessage: String?,
    onChangeAperture: (Float) -> Unit,
    onSelectBokehStyle: (BokehStyle) -> Unit,
    onSetFocusPoint: (Float, Float) -> Unit,
    onSaveJpeg: () -> Unit,
    onDismissStatus: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler { onBack() }

    val haptic = LocalHapticFeedback.current
    var bokehRendererRef by remember { mutableStateOf<BokehRenderer?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showOriginal by remember { mutableStateOf(false) }

    // Upload image + DA3-SMALL depth + ML Kit mask to GPU memory ONCE per capture
    LaunchedEffect(captureMaps, bokehRendererRef) {
        val renderer = bokehRendererRef ?: return@LaunchedEffect
        renderer.submitFullFrame(
            BokehFrameData(
                imageBitmap = captureMaps.sourceBitmap,
                depthData = captureMaps.depthData,
                depthWidth = captureMaps.depthWidth,
                depthHeight = captureMaps.depthHeight,
                maskData = captureMaps.maskData,
                maskWidth = captureMaps.maskWidth,
                maskHeight = captureMaps.maskHeight,
            ),
        )
    }

    val renderParams = remember(apertureFStop, bokehStyle, focusPoint) {
        BokehRenderParams(
            apertureFStop = apertureFStop,
            focusX = focusPoint.first,
            focusY = focusPoint.second,
            bokehStyle = bokehStyle,
            sampleCount = BokehRenderer.CAPTURE_SAMPLE_COUNT,
            liveMaskOnly = false,
            mirrorHorizontal = false,
        )
    }

    // Match BokehRenderer's center-crop UV scaling so tap-to-refocus & reticle align precisely
    val imgAspect = captureMaps.sourceBitmap.width.toFloat() /
        captureMaps.sourceBitmap.height.coerceAtLeast(1).toFloat()
    val viewAspect = viewportSize.width.toFloat() /
        viewportSize.height.coerceAtLeast(1).toFloat()
    val cropX = if (imgAspect > viewAspect) viewAspect / imgAspect else 1f
    val cropY = if (imgAspect > viewAspect) 1f else imgAspect / viewAspect

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 1. Top Studio Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("portrait_review_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back to camera",
                    tint = Color.White,
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Portrait Studio",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val engineLabel = when {
                    captureMaps.usedDepthModel && captureMaps.usedMattingModel ->
                        "DA3 + MODNet · ${captureMaps.inferenceTimeMs} ms"
                    captureMaps.usedDepthModel ->
                        "DA3-SMALL · ${captureMaps.inferenceTimeMs} ms"
                    captureMaps.usedMattingModel ->
                        "MODNet · ${captureMaps.inferenceTimeMs} ms"
                    else ->
                        "ML Kit mask · ${captureMaps.inferenceTimeMs} ms"
                }
                Text(
                    text = "$engineLabel · 128-tap HDR",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = Color(0xFF9E9EA6),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Surface(
                onClick = { showOriginal = !showOriginal },
                shape = CircleShape,
                color = if (showOriginal) CameraYellow.copy(alpha = 0.22f) else Color(0xFF1C1C20),
                border = BorderStroke(
                    1.dp,
                    if (showOriginal) CameraYellow else Color(0x33FFFFFF),
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("portrait_compare_original_button"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Compare,
                        contentDescription = "Toggle original photo",
                        tint = if (showOriginal) CameraYellow else Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = if (showOriginal) "Orig" else "Edit",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (showOriginal) CameraYellow else Color.White,
                    )
                }
            }

            Button(
                onClick = onSaveJpeg,
                enabled = !isExporting,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = CameraYellow,
                    contentColor = Color.Black,
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("portrait_save_jpeg_button"),
            ) {
                if (isExporting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = Color.Black,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.SaveAlt,
                        contentDescription = "Save Portrait JPEG",
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (isExporting) "Saving" else "Save",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                )
            }
        }

        // 2. Central Interactive 60 FPS GPU Portrait Canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0A0C))
                .onSizeChanged { viewportSize = it }
                .pointerInput(cropX, cropY, viewportSize) {
                    detectTapGestures { pos ->
                        val vx = (pos.x / viewportSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val vy = (pos.y / viewportSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val imgU = ((vx - 0.5f) * cropX + 0.5f).coerceIn(0f, 1f)
                        val imgV = ((vy - 0.5f) * cropY + 0.5f).coerceIn(0f, 1f)
                        showOriginal = false
                        onSetFocusPoint(imgU, imgV)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                },
        ) {
            BokehGlSurfaceView(
                params = renderParams,
                onRendererReady = { renderer -> bokehRendererRef = renderer },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("portrait_review_gl_surface"),
            )

            if (showOriginal) {
                Image(
                    bitmap = captureMaps.sourceBitmap.asImageBitmap(),
                    contentDescription = "Original portrait photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // Crisp focus plane indicator mapped back from image UV to view pixels
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val sx = (((focusPoint.first - 0.5f) / cropX) + 0.5f) * size.width
                    val sy = (((focusPoint.second - 0.5f) / cropY) + 0.5f) * size.height
                    val center = Offset(sx.coerceIn(24f, size.width - 24f), sy.coerceIn(24f, size.height - 24f))
                    drawCircle(
                        color = CameraYellow.copy(alpha = 0.92f),
                        radius = 22.dp.toPx(),
                        center = center,
                        style = Stroke(width = 1.75.dp.toPx()),
                    )
                    drawCircle(
                        color = CameraYellow,
                        radius = 3.dp.toPx(),
                        center = center,
                    )
                }
            }

            // Hint pill (top-left)
            Surface(
                shape = RoundedCornerShape(50),
                color = Color(0x99000000),
                border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp),
            ) {
                Text(
                    text = if (showOriginal) "ORIGINAL" else "TAP TO REFOCUS",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = if (showOriginal) Color.White else CameraYellow,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }

            // Transient export/status notice
            if (statusMessage != null) {
                Surface(
                    onClick = onDismissStatus,
                    shape = RoundedCornerShape(50),
                    color = Color(0xDD0E0E12),
                    border = BorderStroke(1.dp, CameraYellow.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 14.dp, start = 16.dp, end = 16.dp),
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = CameraYellow,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }
        }

        // 3. Persistent Non-Destructive Bokeh Controls (cached GPU textures, zero re-inference)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            PortraitControlsPanel(
                apertureFStop = apertureFStop,
                bokehStyle = bokehStyle,
                engineBadge = captureMaps.executionProvider,
                onChangeAperture = { f ->
                    showOriginal = false
                    onChangeAperture(f)
                },
                onSelectBokehStyle = { s ->
                    showOriginal = false
                    onSelectBokehStyle(s)
                },
            )
        }
    }
}
