package space.vrplayer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import space.vrplayer.player.PlaybackSettings
import space.vrplayer.player.RenderPreset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import space.vrplayer.cloud115.TokenManager115

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { PlaybackSettings(context) }
    var preset by remember { mutableStateOf(settings.preset) }
    var match by remember { mutableStateOf(settings.matchRate) }
    var stats by remember { mutableStateOf(settings.stats) }
    var fast by remember { mutableStateOf(settings.fastSeek) }
    var loggedIn by remember { mutableStateOf(TokenManager115.isLoggedIn) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("设置") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("VR 播放", style = MaterialTheme.typography.titleLarge)
            Text("下次播放时生效", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (option in RenderPreset.entries) {
                    FilterChip(selected = preset == option, onClick = {
                        settings.preset = option
                        preset = option
                    }, label = { Text(option.label) })
                }
            }
            val msaa = if (preset.samples == 1) "关闭" else "${preset.samples}×"
            Text("渲染倍率 ${preset.scale}×  ·  MSAA $msaa")
            Toggle("自动匹配头显刷新率", match) { settings.matchRate = it; match = it }
            Toggle("显示性能面板", stats) { settings.stats = it; stats = it }
            Toggle("快进快退时优先跳到附近关键帧", fast) { settings.fastSeek = it; fast = it }
            Text("115 网盘", style = MaterialTheme.typography.titleLarge)
            Text("当前登录：${if (loggedIn) "已登录" else "未登录"}")
            Button(
                onClick = {
                    TokenManager115.clear(context)
                    loggedIn = false
                },
                enabled = loggedIn,
            ) { Text("清除 115 登录") }
        }
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = change)
    }
}
