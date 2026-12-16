package fyi.slot.konkr

import android.content.Context
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.SurfaceView
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay

private const val EGL_CONTEXT_CLIENT_VERSION = 0x3098
private const val EGL_OPENGL_ES2_BIT = 0x0004
private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040

/**
 * Prefers an OpenGL ES 3 config (RGB888, no alpha/depth/stencil, as the default
 * chooser gave for ES 2) and falls back to an ES 2 config when none exists.
 */
private class SlotEglConfig : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        for (renderable in intArrayOf(EGL_OPENGL_ES3_BIT_KHR, EGL_OPENGL_ES2_BIT)) {
            pick(egl, display, renderable)?.let { return it }
        }
        throw IllegalArgumentException("No EGL config for OpenGL ES 2 or 3")
    }

    private fun pick(egl: EGL10, display: EGLDisplay, renderable: Int): EGLConfig? {
        val spec = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 0,
            EGL10.EGL_DEPTH_SIZE, 0,
            EGL10.EGL_STENCIL_SIZE, 0,
            EGL10.EGL_RENDERABLE_TYPE, renderable,
            EGL10.EGL_NONE,
        )
        val count = IntArray(1)
        if (!egl.eglChooseConfig(display, spec, null, 0, count) || count[0] <= 0) return null
        val configs = arrayOfNulls<EGLConfig>(count[0])
        if (!egl.eglChooseConfig(display, spec, configs, count[0], count)) return null
        val found = configs.filterNotNull()
        // Prefer exactly RGB888 without alpha, depth or stencil over larger formats.
        return found.firstOrNull { exact(egl, display, it) } ?: found.firstOrNull()
    }

    private fun attribute(egl: EGL10, display: EGLDisplay, config: EGLConfig, name: Int): Int {
        val value = IntArray(1)
        return if (egl.eglGetConfigAttrib(display, config, name, value)) value[0] else -1
    }

    private fun exact(egl: EGL10, display: EGLDisplay, config: EGLConfig): Boolean =
        attribute(egl, display, config, EGL10.EGL_RED_SIZE) == 8 &&
            attribute(egl, display, config, EGL10.EGL_GREEN_SIZE) == 8 &&
            attribute(egl, display, config, EGL10.EGL_BLUE_SIZE) == 8 &&
            attribute(egl, display, config, EGL10.EGL_ALPHA_SIZE) == 0 &&
            attribute(egl, display, config, EGL10.EGL_DEPTH_SIZE) == 0 &&
            attribute(egl, display, config, EGL10.EGL_STENCIL_SIZE) == 0
}

/** Tries an ES 3 context first (only on a config that supports ES 3), then ES 2. */
private class SlotEglContext : GLSurfaceView.EGLContextFactory {
    override fun createContext(egl: EGL10, display: EGLDisplay, config: EGLConfig): EGLContext {
        val renderable = IntArray(1)
        val es3 = egl.eglGetConfigAttrib(display, config, EGL10.EGL_RENDERABLE_TYPE, renderable) &&
            (renderable[0] and EGL_OPENGL_ES3_BIT_KHR) != 0
        if (es3) {
            val context = egl.eglCreateContext(
                display, config, EGL10.EGL_NO_CONTEXT,
                intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL10.EGL_NONE),
            )
            if (context != null && context != EGL10.EGL_NO_CONTEXT) {
                Log.i("SlotPresenter", "EGL context ES 3")
                return context
            }
        }
        Log.i("SlotPresenter", "EGL context ES 2" + if (es3) " (ES 3 context refused)" else "")
        return egl.eglCreateContext(
            display, config, EGL10.EGL_NO_CONTEXT,
            intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE),
        )
    }

    override fun destroyContext(egl: EGL10, display: EGLDisplay, context: EGLContext) {
        if (!egl.eglDestroyContext(display, context)) {
            Log.e("SlotPresenter", "eglDestroyContext failed: 0x" + Integer.toHexString(egl.eglGetError()))
        }
    }
}

/** GLSurfaceView presenter. All native session commands run on its GL thread. */
internal class SlotPresenter(context: Context, renderer: GLSurfaceView.Renderer) {
    private val gl = GLSurfaceView(context).apply {
        // Replaces setEGLContextClientVersion(2): ES 3 when available, else ES 2.
        setEGLConfigChooser(SlotEglConfig())
        setEGLContextFactory(SlotEglContext())
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        isFocusableInTouchMode = true
        requestFocus()
    }
    val surfaceView: SurfaceView get() = gl
    var renderMode: Int
        get() = gl.renderMode
        set(value) { gl.renderMode = value }
    fun requestRender() = gl.requestRender()
    fun queueEvent(command: Runnable) = gl.queueEvent(command)
    fun onPause() = gl.onPause()
    fun onResume() = gl.onResume()
    // GLSurfaceView releases its EGL context itself on detach.
    fun close() = Unit
}
