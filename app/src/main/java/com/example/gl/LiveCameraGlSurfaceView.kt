package com.example.gl

import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.example.color.CubeLut3D

@Composable
fun LiveCameraGlSurfaceView(
    params: LivePreviewParams,
    activeCubeLut: CubeLut3D?,
    onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    modifier: Modifier = Modifier,
) {
    val holder = remember { arrayOfNulls<GLSurfaceView>(1) }
    val renderer = remember {
        LiveCameraGlRenderer(
            onSurfaceTextureReady = onSurfaceTextureReady,
            onFrameAvailableRequest = { holder[0]?.requestRender() },
        )
    }

    LaunchedEffect(params) {
        renderer.params = params
        holder[0]?.requestRender()
    }

    LaunchedEffect(activeCubeLut) {
        renderer.setCubeLut(activeCubeLut)
        holder[0]?.requestRender()
    }

    DisposableEffect(Unit) {
        onDispose {
            renderer.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            GLSurfaceView(ctx).apply {
                setEGLContextClientVersion(3)
                preserveEGLContextOnPause = true
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                holder[0] = this
            }
        },
        update = { glView ->
            holder[0] = glView
            renderer.params = params
            glView.requestRender()
        },
    )
}
