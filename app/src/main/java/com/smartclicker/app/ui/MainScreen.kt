package com.smartclicker.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smartclicker.app.R
import com.smartclicker.app.data.repository.ScriptRepository
import com.smartclicker.app.domain.model.ScaleMode
import com.smartclicker.app.domain.model.Script
import com.smartclicker.app.domain.state.AppState
import com.smartclicker.app.domain.state.RecordingState
import com.smartclicker.app.overlay.OverlayActions
import com.smartclicker.app.service.FloatingOverlayService
import com.smartclicker.app.service.SmartClickerAccessibilityService
import com.smartclicker.app.shizuku.LiveTouchReader
import com.smartclicker.app.utils.Constants
import rikka.shizuku.Shizuku
import kotlinx.coroutines.launch

private fun accessibilityEnabled(context: Context): Boolean {
    val me = ComponentName(context, SmartClickerAccessibilityService::class.java)
    val enabled = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
}

private fun notificationsGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
        context, Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(repository: ScriptRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scripts by repository.observeScripts().collectAsStateWithLifecycle(emptyList())
    val recording by AppState.recordingState.collectAsStateWithLifecycle()

    var overlay by remember { mutableStateOf(false) }
    var accessibility by remember { mutableStateOf(false) }
    var notifications by remember { mutableStateOf(false) }
    var shizukuRunning by remember { mutableStateOf(false) }
    var shizukuGranted by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Script?>(null) }

    fun refresh() {
        overlay = Settings.canDrawOverlays(context)
        accessibility = accessibilityEnabled(context)
        notifications = notificationsGranted(context)
        shizukuRunning = LiveTouchReader.isRunning()
        shizukuGranted = LiveTouchReader.isAvailable()
    }
    // Shizuku подключается асинхронно и отвечает на запрос разрешения через слушатели
    DisposableEffect(Unit) {
        val received = Shizuku.OnBinderReceivedListener { refresh() }
        val dead = Shizuku.OnBinderDeadListener { refresh() }
        val result = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(result)
        onDispose {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
            Shizuku.removeRequestPermissionResultListener(result)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
    val askNotifications = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh() }
    val ready = overlay && accessibility
    val appUri = Uri.parse("package:" + context.packageName)

    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
            LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (!overlay) item {
                    PermissionCard(R.string.perm_overlay_title, R.string.perm_overlay_desc) {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, appUri))
                    }
                }
                if (!accessibility) item {
                    PermissionCard(R.string.perm_accessibility_title, R.string.perm_accessibility_desc) {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        Text(stringResource(R.string.restricted_hint), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri)
                            )
                        }) { Text(stringResource(R.string.open_settings)) }
                    }
                }
                if (!notifications) item {
                    PermissionCard(R.string.perm_notifications_title, R.string.perm_notifications_desc) {
                        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(stringResource(R.string.live_title), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(when {
                                shizukuGranted -> R.string.live_ready
                                shizukuRunning -> R.string.live_need_permission
                                else -> R.string.live_not_running
                            }))
                            if (shizukuRunning && !shizukuGranted) {
                                Button(onClick = { LiveTouchReader.requestPermission() }) {
                                    Text(stringResource(R.string.grant))
                                }
                            }
                        }
                    }
                }
                item {
                    Button(
                        enabled = ready,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { FloatingOverlayService.start(context) }
                    ) { Text(stringResource(R.string.show_panel)) }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { FloatingOverlayService.stop(context) }
                    ) { Text(stringResource(R.string.hide_panel)) }
                    Text(stringResource(R.string.how_to), style = MaterialTheme.typography.bodySmall)
                    val prefs = remember { context.getSharedPreferences(Constants.STATE_PREFS, Context.MODE_PRIVATE) }
                    var forward by remember { mutableStateOf(prefs.getBoolean(Constants.KEY_FORWARD, false)) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(forward, {
                            forward = it
                            prefs.edit().putBoolean(Constants.KEY_FORWARD, it).apply()
                        })
                        Text(stringResource(R.string.forward_touches), Modifier.padding(start = 12.dp))
                    }
                }
                if (scripts.isEmpty()) item { Text(stringResource(R.string.scripts_empty)) }
                items(scripts, key = { it.id }) { script ->
                    Card(Modifier.fillMaxWidth().clickable { selected = script }) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(script.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    stringResource(R.string.gestures_label) + ": ${script.gestureCount} · " +
                                        "${script.durationMs / 1000.0} s",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Button(enabled = ready, onClick = {
                                val intent = Intent(context, FloatingOverlayService::class.java)
                                    .setAction(OverlayActions.ACTION_START_REPLAY)
                                    .putExtra(OverlayActions.EXTRA_SCRIPT_ID, script.id)
                                ContextCompat.startForegroundService(context, intent)
                                (context as? android.app.Activity)?.moveTaskToBack(true)
                            }) { Text("▶") }
                        }
                    }
                }
            }
        }

        (recording as? RecordingState.Finished)?.let { finished ->
            var name by remember(finished) { mutableStateOf("") }
            fun done() {
                AppState.setRecording(RecordingState.Idle)
                OverlayActions.broadcast(context, OverlayActions.ACTION_DISCARD_RECORDING)
            }
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.save_dialog_title)) },
                text = {
                    OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.script_name)) })
                },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank(), onClick = {
                        scope.launch {
                            repository.saveScript(
                                name.trim(), null, finished.script, emptyList(), 500, 0, ScaleMode.EXACT
                            )
                            done()
                        }
                    }) { Text(stringResource(R.string.save)) }
                },
                dismissButton = { TextButton(onClick = { done() }) { Text(stringResource(R.string.delete)) } }
            )
        }

        selected?.let { script ->
            var delayMs by remember(script.id) { mutableStateOf(script.loopDelayMs.toString()) }
            var jitter by remember(script.id) { mutableStateOf(script.jitterPx.toString()) }
            var mode by remember(script.id) { mutableStateOf(script.scaleMode) }
            AlertDialog(
                onDismissRequest = { selected = null },
                title = { Text(script.name) },
                text = {
                    Column {
                        OutlinedTextField(delayMs, { delayMs = it.filter(Char::isDigit).take(7) },
                            label = { Text(stringResource(R.string.loop_delay)) })
                        OutlinedTextField(jitter, { jitter = it.filter(Char::isDigit).take(2) },
                            label = { Text(stringResource(R.string.jitter)) })
                        listOf(
                            ScaleMode.EXACT to R.string.scale_exact,
                            ScaleMode.ADAPTIVE to R.string.scale_adaptive,
                            ScaleMode.JITTER to R.string.scale_jitter
                        ).forEach { (value, label) ->
                            Row(Modifier.clickable { mode = value }, verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(mode == value, { mode = value })
                                Text(stringResource(label))
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            repository.updateReplaySettings(
                                script.id, delayMs.toIntOrNull() ?: 0,
                                (jitter.toIntOrNull() ?: 0).coerceIn(0, 20), mode
                            )
                        }
                        selected = null
                    }) { Text(stringResource(R.string.save)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        scope.launch { repository.deleteScript(script.id) }
                        selected = null
                    }) { Text(stringResource(R.string.delete)) }
                }
            )
        }
    }
}

@Composable
private fun PermissionCard(title: Int, desc: Int, onGrant: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(desc), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onGrant) { Text(stringResource(R.string.grant)) }
        }
    }
}
