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
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun updateParams(params: HdrRenderParams) {
        renderer.params = params
    }

    fun setStackedResult(result: StackedHdrResult?) {
        renderer.setStackedResult(result)
    }

    fun setDcpProfile(profile: DcpProfile?) {
        renderer.setDcpProfile(profile)
    }

    fun setCubeLut(lut: CubeLut3D?) {
        renderer.setCubeLut(lut)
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
