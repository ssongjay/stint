package dev.stint.app.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal expect fun ScreenBackHandler(enabled: Boolean, onBack: () -> Unit)

@Composable
internal fun ScreenCloseButton(label: String, onClose: () -> Unit, enabled: Boolean = true) {
    IconButton(
        onClick = onClose,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Text("×", style = MaterialTheme.typography.headlineSmall, color = if (enabled) Ink else InkMuted.copy(alpha = .45f))
    }
}
