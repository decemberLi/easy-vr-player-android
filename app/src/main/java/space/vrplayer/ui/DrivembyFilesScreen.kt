package space.vrplayer.ui

import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import space.vrplayer.emby.*

@Composable
internal fun RememberDavPassword(checked: Boolean, enabled: Boolean, modifier: Modifier, onChange: (Boolean) -> Unit) {
    Row(
        modifier.toggleable(checked, enabled, Role.Checkbox, onChange).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text("在本机加密保存连接密码，供文件浏览使用", Modifier.padding(start = 8.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DrivembyFilesScreen(account: EmbySession, root: HttpUrl, onBack: () -> Unit) {
    val context = LocalContext.current
    var path by remember { mutableStateOf(emptyList<DavEntry>()) }
    val directory = path.lastOrNull()?.url ?: root
    var password by remember { mutableStateOf(EmbyStore.davPassword) }
    var persist by remember { mutableStateOf(false) }
    val dav = remember(password) { password?.let { DrivembyDav(root, account.username, it) } }
    var refresh by remember { mutableIntStateOf(0) }
    var query by remember(directory) { mutableStateOf("") }
    var entries by remember(directory, dav, refresh) { mutableStateOf<List<DavEntry>?>(null) }
    var error by remember(directory, refresh) { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<DavEntry?>(null) }

    fun back() {
        if (path.isEmpty()) onBack() else path = path.dropLast(1)
    }

    fun resetPassword() {
        EmbyStore.setDavPassword(account, null, false)
        password = null
    }

    LaunchedEffect(dav, directory, refresh) {
        if (dav == null) return@LaunchedEffect
        error = null
        try {
            val children = dav.list(directory)
            Log.i("DrivembyDav", "list depth=${path.size} entries=${children.size} folders=${children.count { it.folder }}")
            entries = children
            if (EmbyStore.davPassword == null) EmbyStore.setDavPassword(account, password, persist)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DrivembyDav.PasswordRequired) {
            Log.w("DrivembyDav", "list authentication required")
            resetPassword()
            error = "连接密码无效或已过期，请重新输入"
        } catch (e: Exception) {
            Log.w("DrivembyDav", "list failed depth=${path.size} type=${e.javaClass.simpleName}")
            error = if (e is EmbyError) e.message else "无法读取目录，请检查网络和 Drivemby 的 WebDAV 设置"
        }
    }

    BackHandler { back() }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopAppBar(
            title = { Text(path.lastOrNull()?.name ?: "文件浏览", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = { back() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                }
            },
            actions = {
                if (dav != null) {
                    IconButton(onClick = { refresh++ }, enabled = entries != null || error != null) {
                        Icon(Icons.Filled.Refresh, "刷新")
                    }
                }
            },
        )
        if (dav == null) {
            var input by remember { mutableStateOf("") }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            ) {
                val field = Modifier.widthIn(max = 460.dp).fillMaxWidth()
                Text("使用当前 Drivemby 账号浏览绑定的网盘，无需单独登录 115。", field)
                OutlinedTextField(
                    input, { input = it }, field, singleLine = true,
                    label = { Text("Drivemby 连接密码") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                RememberDavPassword(persist, true, field) { persist = it }
                error?.let { Text(it, field, color = MaterialTheme.colorScheme.error) }
                Button(onClick = { password = input }, modifier = field, enabled = input.isNotEmpty()) {
                    Text("打开网盘")
                }
            }
        } else if (error != null) {
            Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                Button(onClick = { refresh++ }) { Text("重试") }
                TextButton(onClick = { error = null; resetPassword() }) { Text("重新输入连接密码") }
            }
        } else if (entries == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            val visible = remember(entries, query) {
                entries.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (visible.isEmpty()) {
                    Text(
                        when {
                            query.isNotBlank() -> "没有匹配的文件"
                            path.isEmpty() -> "没有可见的网盘，请检查 Drivemby 的来源授权"
                            else -> "空文件夹"
                        },
                        Modifier.align(Alignment.Center),
                    )
                }
                LazyColumn {
                    items(visible, key = { it.url.toString() }) { entry ->
                        ListItem(
                            headlineContent = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingContent = {
                                when {
                                    entry.folder -> Icon(Icons.Filled.Folder, "文件夹", tint = Color(0xFF489BF0))
                                    entry.video -> Icon(Icons.Filled.Movie, "视频")
                                    else -> Icon(Icons.Filled.Description, "文件")
                                }
                            },
                            modifier = Modifier.clickable(enabled = entry.folder || entry.video) {
                                if (entry.folder) path = path + entry else selected = entry
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(16.dp), singleLine = true,
                placeholder = { Text("搜索当前文件夹") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
            )
            selected?.let { video ->
                PlaybackModeDialog(video.name, onCancel = { selected = null }) { mode ->
                    selected = null
                    PlayerLauncher.launch(context, Uri.parse(video.url.toString()), video.name, mode, DavPlayback(dav, video.url))
                }
            }
        }
    }
}
