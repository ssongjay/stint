package dev.stint.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.stint.shared.AppBackground

@Composable
internal fun AppSettingsButton(onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = "설정" },
    ) {
        Canvas(Modifier.size(22.dp)) {
            val stroke = 1.7.dp.toPx()
            drawCircle(Ink, radius = size.minDimension * .31f, style = Stroke(stroke))
            drawCircle(Ink, radius = size.minDimension * .115f, style = Stroke(stroke))
            repeat(8) { index ->
                rotate(index * 45f) {
                    drawLine(
                        color = Ink,
                        start = Offset(center.x, size.height * .065f),
                        end = Offset(center.x, size.height * .19f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

@Composable
internal fun BackgroundSettings(selected: AppBackground, onSelect: (AppBackground) -> Unit) {
    Text("배경색", color = Ink, style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for (background in AppBackground.entries) {
            val isSelected = selected == background
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier.weight(1f)
                    .heightIn(min = 52.dp)
                    .clip(shape)
                    .border(if (isSelected) 2.dp else 1.dp, if (isSelected) Forest else Rule, shape)
                    .selectable(isSelected, role = Role.RadioButton, onClick = { onSelect(background) })
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(22.dp)
                        .background(background.canvasColor(), CircleShape)
                        .border(1.dp, Rule, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (background == AppBackground.CREAM) "기본 크림색" else "흰색",
                    style = MaterialTheme.typography.labelLarge,
                    color = Ink,
                )
            }
        }
    }
}
