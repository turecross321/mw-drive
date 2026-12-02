package ture.mwdrive.car

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.util.Log
import android.view.Surface

/**
 * Decides whether the car surface can be drawn on with the GPU.
 *
 * Android's GPU canvas (Surface.lockHardwareCanvas) aborts the whole process, uncatchably, when the surface still
 * has a stale producer attached (Android Auto keeps a killed process attached after a reinstall or a restart). So
 * before using it we connect to the surface once with plain EGL, where that failure is just an error code, and
 * disconnect again right away. Success = the surface is free and the GPU canvas is safe to use.
 */
object SurfaceProbe {
    private const val TAG = "SurfaceProbe"

    fun gpuUsable(surface: Surface): Boolean {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) return false
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return false
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, n, 0) || n[0] == 0) return false
        val win = EGL14.eglCreateWindowSurface(dpy, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (win == null || win == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "surface not usable (EGL error 0x${Integer.toHexString(EGL14.eglGetError())}): stale producer? using the CPU path")
            return false
        }
        // never made current, so destroying it disconnects from the surface immediately
        EGL14.eglDestroySurface(dpy, win)
        // no eglTerminate: the display is shared with Android's own renderer in this process
        return true
    }
}
