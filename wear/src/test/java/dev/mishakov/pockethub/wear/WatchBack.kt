package dev.mishakov.pockethub.wear

import android.os.Build
import android.os.Looper
import android.window.BackEvent
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowWindowManagerGlobal

internal fun enableWatchBack() {
    if (Build.VERSION.SDK_INT >= 34) ShadowApplication.setEnableOnBackInvokedCallback(true)
}

@Suppress("DEPRECATION")
internal fun WearActivity.watchBack(cancel: Boolean = false) {
    if (Build.VERSION.SDK_INT >= 34) {
        val gesture = ShadowWindowManagerGlobal.startPredictiveBackGesture(BackEvent.EDGE_LEFT)
        requireNotNull(gesture).use {
            it.moveBy(90f, 0f)
            if (cancel) it.cancel()
        }
        shadowOf(Looper.getMainLooper()).idle()
    } else {
        check(!cancel)
        onBackPressed()
    }
}
