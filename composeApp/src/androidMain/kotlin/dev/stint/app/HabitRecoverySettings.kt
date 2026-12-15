package dev.stint.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.stint.app.ui.Clay
import dev.stint.app.ui.Ink
import dev.stint.app.ui.InkMuted

@Composable
internal fun HabitRecoverySettings(
    enabled: Boolean,
    notificationsAllowed: Boolean,
    onEnabledChange: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text("습관 알림", color = Clay, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("놓친 다음 날 다시 시작하기", color = Ink, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    when {
                        enabled && notificationsAllowed -> "오전 9시 이후 Fold에서 작은 행동을 알려드려요."
                        enabled -> "알림 권한을 허용하면 다시 시작 알림을 받을 수 있어요."
                        else -> "이 기기에서만 알림을 받아요."
                    },
                    color = InkMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.width(16.dp))
            Switch(checked = enabled, onCheckedChange = onEnabledChange)
        }
    }
}
