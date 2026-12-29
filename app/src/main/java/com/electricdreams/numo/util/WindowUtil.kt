package com.electricdreams.numo.util

import android.view.Window
import android.view.WindowManager

/**
 * Extension to safely set SOFT_INPUT_ADJUST_RESIZE on a window,
 * hiding the deprecation warning.
 */
@Suppress("DEPRECATION")
fun Window.setSoftInputModeResize() {
    this.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}

/**
 * Blocks or allows screenshots, screen recording and the recent apps preview
 * for this window. Dialogs and bottom sheets have their own windows.
 */
fun Window.setSecure(secure: Boolean) {
    if (secure) {
        addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    } else {
        clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
