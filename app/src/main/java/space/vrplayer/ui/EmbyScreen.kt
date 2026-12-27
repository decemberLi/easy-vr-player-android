package space.vrplayer.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import space.vrplayer.emby.davRoot
import space.vrplayer.emby.isDrivemby
import space.vrplayer.emby.EmbyApi
import space.vrplayer.emby.EmbyError
import space.vrplayer.emby.EmbyItem
import space.vrplayer.emby.EmbyPlayback
import space.vrplayer.emby.EmbySession
import space.vrplayer.emby.EmbyStore
import space.vrplayer.emby.EmbyStream
import javax.net.ssl.SSLException

private fun Exception.displayMessage(): String = when (this) {
    is CancellationException -> throw this
    is EmbyError -> message.orEmpty()
    is SSLException -> "HTTPS 连接失败，请检查证书和服务器地址"
    is SerializationException -> "服务器返回的数据无法识别，请检查是否为 Emby 地址"
    else -> "无法连接 Emby，请检查网络和服务器地址"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmbyScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf(EmbyStore.session) }
    var path by remember { mutableStateOf(emptyList<EmbyItem>()) }
    var expired by remember { mutableStateOf<EmbySession?>(null) }
    var confirmLogout by remember { mutableStateOf(false) }
    val account = session
    val davRoot = remember(account) { account?.davRoot() }
    var showFiles by remember(account) { mutableStateOf(false) }
    if (showFiles && account != null && davRoot != null) {
        DrivembyFilesScreen(account, davRoot) { showFiles = false }
        return
    }

    fun back() {
        if (path.isEmpty()) onBack() else path = path.dropLast(1)
    }

    fun clear() {
        EmbyStore.save(null)
        session = null
        path = emptyList()
    }

    BackHandler { back() }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(path.lastOrNull()?.name ?: "Emby", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = { back() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
            actions = {
                if (davRoot != null) {
                    IconButton(onClick = { showFiles = true }) {
                        Icon(Icons.Filled.Folder, contentDescription = "文件浏览")
                    }
                }
                if (account != null) {
                    TextButton(onClick = { confirmLogout = true }) { Text("退出登录") }
                }
            },
        )
        if (account == null) {
            EmbyLogin(expired) { loggedIn, password, persist ->
                EmbyStore.save(loggedIn)
                EmbyStore.setDavPassword(loggedIn, password, persist)
                expired = null
                session = loggedIn
            }
        } else {
            key(account, path.lastOrNull()?.id) {
                EmbyFolder(account, path.lastOrNull()?.id, onOpen = { path = path + it }) {
                    expired = account
                    clear()
                }
            }
            if (confirmLogout) {
                AlertDialog(
                    onDismissRequest = { confirmLogout = false },
                    title = { Text("退出 Emby 登录？") },
                    text = { Text("${account.username}\n${account.server}") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmLogout = false
                            clear()
                            scope.launch { runCatching { EmbyApi.logout(account) } }
                        }) { Text("退出登录") }
                    },
                    dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("取消") } },
                )
            }
        }
    }
}

@Composable
private fun EmbyLogin(previous: EmbySession?, onLogin: (EmbySession, String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(previous?.server.orEmpty()) }
    var name by remember { mutableStateOf(previous?.username.orEmpty()) }
    var persist by remember(server) { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(if (previous != null) "登录已过期，请重新登录" else null) }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        val field = Modifier.widthIn(max = 460.dp).fillMaxWidth()
        OutlinedTextField(
            server, { server = it }, field, enabled = !loading, singleLine = true,
            label = { Text("服务器地址") }, placeholder = { Text("http://192.168.1.10:8096") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        if (server.trim().startsWith("http://", ignoreCase = true)) {
            Text("HTTP 会明文传输密码和令牌，仅限可信局域网使用。", field, style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(name, { name = it }, field, enabled = !loading, singleLine = true, label = { Text("用户名") })
        OutlinedTextField(
            password, { password = it }, field, enabled = !loading, singleLine = true,
            label = { Text("密码") }, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        if (server.trim().toHttpUrlOrNull()?.isDrivemby() == true) {
            RememberDavPassword(persist, !loading, field) { persist = it }
        }
        error?.let { Text(it, field, color = MaterialTheme.colorScheme.error) }
        Button(
            enabled = !loading && server.isNotBlank() && name.isNotBlank(),
            modifier = field,
            onClick = {
                loading = true
                error = null
                scope.launch {
                    try {
                        onLogin(EmbyApi.login(server, name, password, EmbyStore.deviceId), password, persist)
                    } catch (e: Exception) {
                        error = e.displayMessage()
                    } finally {
                        loading = false
                    }
                }
            },
        ) { Text(if (loading) "连接中…" else "登录") }
    }
}

private class VersionChoice(
    val video: EmbyItem,
    val mode: PlayerLauncher.PlaybackMode,
    val streams: List<EmbyStream>,
)

private class ResumeChoice(val choice: VersionChoice, val stream: EmbyStream, val positionMs: Long)

private fun formatPosition(ms: Long): String {
    val seconds = ms / 1000
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

@Composable
private fun EmbyFolder(
    account: EmbySession,
    parent: String?,
    onOpen: (EmbyItem) -> Unit,
    onExpired: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(emptyList<EmbyItem>()) }
    var next by remember { mutableStateOf<Int?>(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<EmbyItem?>(null) }
    var versions by remember { mutableStateOf<VersionChoice?>(null) }
    var resume by remember { mutableStateOf<ResumeChoice?>(null) }
    var launched by remember { mutableStateOf<EmbyItem?>(null) }

    fun request(action: suspend () -> Unit) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                if (e is EmbyError && e.expired) onExpired() else error = e.displayMessage()
            } finally {
                loading = false
            }
        }
    }

    fun loadPage() {
        val start = next ?: return
        request {
            val page = EmbyApi.browse(account, parent, start)
            entries = entries + page.items
            next = page.next
        }
    }

    suspend fun refresh(video: EmbyItem): EmbyItem {
        val latest = EmbyApi.latestItem(account, video)
        entries = entries.map { if (it.id == video.id) latest else it }
        return latest
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                launched?.let { video ->
                    launched = null
                    request { refresh(video) }
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    fun play(choice: VersionChoice, stream: EmbyStream, startMs: Long) {
        launched = choice.video
        resume = null
        PlayerLauncher.launch(
            context, Uri.parse(stream.url.toString()), choice.video.title, choice.mode, EmbyPlayback(stream, startMs),
        )
    }

    fun choose(choice: VersionChoice, stream: EmbyStream) {
        versions = null
        val position = choice.video.resumeMs(stream.runtime)
        if (position > 0) resume = ResumeChoice(choice, stream, position) else play(choice, stream, 0)
    }

    LaunchedEffect(Unit) { loadPage() }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(entries) { item ->
                Card(
                    enabled = !loading,
                    onClick = { if (item.folder) onOpen(item) else selected = item },
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(if (item.folder) Icons.Filled.Folder else Icons.Filled.Movie, null, Modifier.size(48.dp))
                        Spacer(Modifier.height(8.dp))
                        Text(item.title, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
                        val position = item.resumeMs(null)
                        if (!item.folder && position > 0) {
                            Text("已播至 ${formatPosition(position)}", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (next != null && !loading) {
                item { Button(onClick = { loadPage() }) { Text(if (next == 0) "重试" else "加载更多") } }
            }
        }
        if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
        if (entries.isEmpty() && next == null) Text("这里没有视频或文件夹", Modifier.align(Alignment.Center))
    }

    selected?.let { video ->
        PlaybackModeDialog(video.title, onCancel = { selected = null }) { mode ->
            selected = null
            request {
                val streams = EmbyApi.streams(account, video.id)
                val choice = VersionChoice(refresh(video), mode, streams)
                if (streams.size == 1) choose(choice, streams.single()) else versions = choice
            }
        }
    }
    versions?.let { choice ->
        AlertDialog(
            onDismissRequest = { versions = null },
            title = { Text("选择视频版本") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    choice.streams.forEach { stream ->
                        TextButton(onClick = { choose(choice, stream) }) { Text(stream.name) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { versions = null }) { Text("取消") } },
        )
    }
    resume?.let { point ->
        AlertDialog(
            onDismissRequest = { resume = null },
            title = { Text("继续播放？") },
            text = { Text("${point.choice.video.title}\n上次播放至 ${formatPosition(point.positionMs)}") },
            confirmButton = {
                Button(onClick = { play(point.choice, point.stream, point.positionMs) }) { Text("继续播放") }
            },
            dismissButton = {
                TextButton(onClick = { play(point.choice, point.stream, 0) }) { Text("从头播放") }
            },
        )
    }
    error?.let {
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Emby") },
            text = { Text(it) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("确定") } },
        )
    }
}
