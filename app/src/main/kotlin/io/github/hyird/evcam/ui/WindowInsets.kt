package io.github.hyird.evcam.ui

import android.view.View
import android.view.WindowInsets

internal fun View.padForSystemBars() {
    setOnApplyWindowInsetsListener { view, insets ->
        val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }
}
