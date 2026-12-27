package com.example.gl

import android.opengl.GLSurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.example.color.CubeLut3D

@Composable
fun LiveRawGlSurfaceView(
    params: LiveRawPreviewParams,
    activeCubeLut: CubeLut3D?,
    onRendererReady: (LiveRawGlRenderer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewHolder = remember { arrayOfNulls<GLSurfaceView>(1) }
    val renderer = remember {
        LiveRawGlRenderer(
            onRequestRender = { viewHolder[0]?.requestRender() },
        )
    }

    LaunchedEffect(renderer) {
        onRendererReady(renderer)
    }

    LaunchedEffect(params) {
        renderer.params = params
        viewHolder[0]?.requestRender()
    }

    LaunchedEffect(activeCubeLut) {
        renderer.setCubeLut(activeCubeLut)
        viewHolder[0]?.requestRender()
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            GLSurfaceView(ctx).apply {
                setEGLContextClientVersion(3)
                preserveEGLContextOnPause = true
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                viewHolder[0] = this
            }
        },
        update = { glView ->
            viewHolder[0] = glView
            renderer.params = params
            glView.requestRender()
        },
    )
}
