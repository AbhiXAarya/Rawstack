package com.example.gl

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import com.example.color.CubeLut3D
import com.example.color.DcpProfile
import com.example.raw.StackedHdrResult

class HdrGlSurfaceView(context: Context) : GLSurfaceView(context) {

    val renderer: HdrGlRenderer = HdrGlRenderer()
    var onSplitDragged: ((Float) -> Unit)? = null

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun updateParams(params: HdrRenderParams) {
        renderer.params = params
        val desiredMode = if (params.showClippingZebra) {
            RENDERMODE_CONTINUOUSLY
        } else {
            RENDERMODE_WHEN_DIRTY
        }
        if (renderMode != desiredMode) {
            renderMode = desiredMode
        }
        requestRender()
    }

    fun setStackedResult(result: StackedHdrResult?) {
        renderer.setStackedResult(result)
        requestRender()
    }

    fun setDcpProfile(profile: DcpProfile?) {
        renderer.setDcpProfile(profile)
        requestRender()
    }

    fun setCubeLut(lut: CubeLut3D?) {
        renderer.setCubeLut(lut)
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (renderer.params.splitCompareEnabled && width > 0) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE -> {
                    val pos = (event.x / width.toFloat()).coerceIn(0.05f, 0.95f)
                    onSplitDragged?.invoke(pos)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }
}
