package dev.stint.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf

internal class WindowBackAction {
    var onBack: (() -> Unit)? = null

    fun invoke(): Boolean {
        val handler = onBack ?: return false
        handler()
        return true
    }
}

internal val LocalWindowBackAction = staticCompositionLocalOf<WindowBackAction?> { null }

@Composable
internal actual fun ScreenBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val action = LocalWindowBackAction.current
    val latestBack by rememberUpdatedState(onBack)
    DisposableEffect(action, enabled) {
        val handler: () -> Unit = { latestBack() }
        if (enabled) action?.onBack = handler
        onDispose {
            if (action?.onBack === handler) action?.onBack = null
        }
    }
}
