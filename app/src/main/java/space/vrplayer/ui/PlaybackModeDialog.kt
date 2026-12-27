package space.vrplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun PlaybackModeDialog(
    title: String,
    onCancel: () -> Unit,
    onSelect: (PlayerLauncher.PlaybackMode) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("选择播放方式") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                PlaybackModeOption(
                    title = "普通播放",
                    description = "在手机屏幕上播放，适合当前流程测试",
                    onClick = { onSelect(PlayerLauncher.PlaybackMode.Normal) },
                )
                PlaybackModeOption(
                    title = "VR 播放",
                    description = "进入沉浸式 VR 播放器",
                    onClick = { onSelect(PlayerLauncher.PlaybackMode.Vr) },
                )
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

@Composable
private fun PlaybackModeOption(
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(description, style = MaterialTheme.typography.bodySmall)
    }
}
