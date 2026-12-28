package com.example.gl

import android.opengl.GLSurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Reusable OpenGL ES 3.0 Compose host for [BokehRenderer].
 * Used for both Stage A live Portrait viewfinder (20-tap) and Stage B instant
 * non-destructive post-capture review (64-tap).
 */
@Composable
fun BokehGlSurfaceView(
    params: BokehRenderParams,
    onRendererReady: (BokehRenderer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewHolder = remember { arrayOfNulls<GLSurfaceView>(1) }
    val renderer = remember {
        BokehRenderer(
            onRequestRender = { viewHolder[0]?.requestRender() },
        )
    }

    LaunchedEffect(renderer) {
        onRendererReady(renderer)
    }

    LaunchedEffect(params) {
        renderer.updateParams(params)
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
