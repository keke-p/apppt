package net.hasumi.apppt.hub

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.io.IOException

class MainActivity : ComponentActivity() {
    /** 一覧ページのリンク（apppt-hub://enroll?server=...）で渡された URL。 */
    private var linkedServer by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        readLink(intent)
        val hub = Hub.get(this)
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    HubScreen(hub, linkedServer)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readLink(intent)
    }

    private fun readLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "apppt-hub") linkedServer = uri.getQueryParameter("server").orEmpty()
    }
}

@Composable
private fun HubScreen(hub: HubCore, linkedServer: String) {
    val state by hub.state.collectAsStateWithLifecycle()
    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("apppt ハブ", style = MaterialTheme.typography.headlineSmall)
        val account = state.account
        if (account == null || state.revoked) {
            if (state.revoked) {
                Text("この端末の登録は失効しています。使い続けるには、登録し直してください。", color = MaterialTheme.colorScheme.error)
            }
            state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            EnrollForm(hub, linkedServer.ifEmpty { account?.server.orEmpty() }, account?.deviceName)
        } else {
            Status(hub, state, account)
        }
    }
}

@Composable
private fun EnrollForm(hub: HubCore, initialServer: String, initialName: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by rememberSaveable(initialServer) { mutableStateOf(initialServer) }
    var code by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable {
        mutableStateOf(
            initialName ?: Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL,
        )
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Text("パソコンなどで管理画面（https://サーバー/admin/）を開き、「登録番号を発行する」を押して、表示された番号を入力してください。")
    OutlinedTextField(
        server, { server = it }, Modifier.fillMaxWidth(), label = { Text("サーバー") },
        placeholder = { Text("apps.example.net") }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    OutlinedTextField(
        code, { v -> code = v.filter { it in '0'..'9' }.take(8) }, Modifier.fillMaxWidth(), label = { Text("登録番号（8桁）") },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("この端末の名前") }, singleLine = true)
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Button(
        onClick = {
            val url = HubApi.normalizeServer(server)
            if (url == null) {
                error = "サーバーは https:// で始まるアドレスか、ホスト名で入力してください"
                return@Button
            }
            busy = true
            error = null
            scope.launch {
                try {
                    hub.enroll(url, code, name.trim())
                    hub.sync()
                } catch (e: IOException) {
                    error = HubCore.describe(e)
                } finally {
                    busy = false
                }
            }
        },
        enabled = !busy && code.length == 8 && name.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (busy) "登録しています…" else "登録する") }
}

@Composable
private fun Status(hub: HubCore, state: HubState, account: Account) {
    val scope = rememberCoroutineScope()
    var releases by remember { mutableStateOf<List<Release>?>(null) }
    var installed by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                hub.sync()
                installed = hub.installedVersions()
                releases = hub.releases()
            } catch (_: IOException) {
                // 同期の失敗は state.lastError に出る。一覧は前のまま残す
            } finally {
                busy = false
            }
        }
    }
    // 開いたとき・戻ってきたとき（インストールの後など）に揃える。DL リンクの期限も更新される
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(account.deviceName, style = MaterialTheme.typography.titleMedium)
            Text(account.server, style = MaterialTheme.typography.bodySmall)
            Text("最終同期：" + (state.lastSyncAt?.let { DateUtils.getRelativeTimeSpanString(it).toString() } ?: "まだ"))
            if (state.pendingCount > 0) Text("送信待ちの変更：${state.pendingCount} 件")
            state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { refresh() }, enabled = !busy, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(if (busy) "同期しています…" else "今すぐ同期")
            }
        }
    }

    Text("アプリ", style = MaterialTheme.typography.titleMedium)
    releases?.forEach { ReleaseCard(it, installed[it.`package`], state) }
        ?: Text(if (busy) "読み込んでいます…" else "一覧を読み込めませんでした")

    TextButton(onClick = { confirmForget = true }) { Text("この端末の登録を消す") }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("登録を消しますか？") },
            text = { Text("この端末では設定が同期されなくなります。各アプリの設定は残ります。サーバー側の登録は、管理画面で失効させてください。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmForget = false
                    scope.launch { hub.forget() }
                }) { Text("消す") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("やめる") } },
        )
    }
}

@Composable
private fun ReleaseCard(release: Release, installed: Long?, state: HubState) {
    val context = LocalContext.current
    val synced = state.units.filter { it.app == release.`package` }.maxByOrNull { it.schemaVersion }?.items?.size ?: 0
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(release.label, style = MaterialTheme.typography.titleSmall)
                Text(
                    when {
                        installed == null -> "未インストール（最新 ${release.versionName}）"
                        installed < release.versionCode -> "更新があります：${release.versionName}（$installed → ${release.versionCode}）"
                        else -> "最新です（$installed）"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (synced > 0) Text("同期中の設定：$synced 件", style = MaterialTheme.typography.bodySmall)
            }
            if (installed == null || installed < release.versionCode) {
                TextButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "ブラウザがありません", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("ダウンロード") }
            }
        }
    }
}
