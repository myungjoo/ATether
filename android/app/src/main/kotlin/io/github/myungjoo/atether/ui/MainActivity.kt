package io.github.myungjoo.atether.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.github.myungjoo.atether.R
import io.github.myungjoo.atether.app
import io.github.myungjoo.atether.data.PairedHost
import io.github.myungjoo.atether.data.Settings
import io.github.myungjoo.atether.data.SettingsState
import io.github.myungjoo.atether.data.UsageSnapshot
import io.github.myungjoo.atether.data.limitReached
import io.github.myungjoo.atether.relay.PairingRequest
import io.github.myungjoo.atether.service.RelayService
import io.github.myungjoo.atether.service.RelayState
import io.github.myungjoo.atether.service.RelayStatus
import io.github.myungjoo.atether.service.WifiDirectController
import io.github.myungjoo.atether.service.WifiState
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    /** Bumped on every resume, so state changed in system settings is read again. */
    private val resumes = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AtetherTheme { MainScreen(resumes.intValue) } }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
    }
}

@Composable
private fun AtetherTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun MainScreen(resumes: Int) {
    val context = LocalContext.current
    val app = context.app
    val status by RelayState.status.collectAsState()
    val settings by app.settings.state.collectAsState()
    val usage by app.usage.snapshot.collectAsState()
    val hosts by app.pairing.hosts.collectAsState()
    val pending by app.pairing.pending.collectAsState()
    var wifiPermissionDenied by remember { mutableStateOf(false) }

    val wifiPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val granted = WifiDirectController.hasPermission(context)
        wifiPermissionDenied = !granted
        if (granted) RelayService.start(context, RelayService.ACTION_WIFI_START)
    }
    // Sharing starts either way; without notifications, pairing requests show only in the app.
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        RelayService.start(context, RelayService.ACTION_START)
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            RiskCard()
            val limitReached = settings.limitReached(usage)
            StatusCard(
                status,
                limitReached,
                onStart = {
                    if (needsNotificationPermission(context)) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else RelayService.start(context, RelayService.ACTION_START)
                },
                onStop = { RelayService.stop(context) },
            )
            WifiCard(
                status = status,
                settings = settings,
                limitReached = limitReached,
                permissionDenied = wifiPermissionDenied,
                onStart = {
                    if (WifiDirectController.hasPermission(context)) RelayService.start(context, RelayService.ACTION_WIFI_START)
                    else wifiPermission.launch(WifiDirectController.permissions())
                },
                onStop = { RelayService.command(context, RelayService.ACTION_WIFI_STOP) },
                onSettings = app.settings::update,
                onIdleMinutes = { minutes ->
                    app.settings.update { it.copy(wifiIdleMinutes = minutes) }
                    if (status.running) RelayService.command(context, RelayService.ACTION_CHECK_IDLE)
                },
            )
            UsageCard(usage, settings, app.settings::update)
            HostsCard(hosts) { app.pairing.remove(it) }
            ToolsCard(resumes, settings, app.settings::update)
        }
    }
    pending?.let { PairingDialog(it.request, onDecide = app.pairing::decide) }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, modifier = Modifier.padding(start = 16.dp))
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun RiskCard() {
    SectionCard(stringResource(R.string.risk_title)) { Note(stringResource(R.string.risk_text)) }
}

@Composable
private fun StatusCard(status: RelayStatus, limitReached: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    SectionCard(stringResource(R.string.status_title)) {
        if (status.running) {
            OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_stop)) }
            val families = listOfNotNull("IPv4".takeIf { status.ipv4 }, "IPv6".takeIf { status.ipv6 }).joinToString(" + ")
            val cellular = if (status.standby) stringResource(R.string.cellular_standby)
            else if (!status.cellular) stringResource(R.string.cellular_unavailable)
            else if (families.isEmpty()) stringResource(R.string.cellular_available)
            else stringResource(R.string.cellular_available_families, families)
            InfoRow(stringResource(R.string.cellular_label), cellular)
            val usb = when {
                status.usbHost != null -> status.usbHost
                status.usbLinked -> stringResource(R.string.usb_waiting)
                else -> stringResource(R.string.usb_none)
            }
            InfoRow(stringResource(R.string.usb_label), usb)
            if (status.wifiState == WifiState.ON) {
                InfoRow(stringResource(R.string.wifi_hosts_label), status.wifiHosts.ifEmpty { listOf("0") }.joinToString(", "))
                InfoRow(stringResource(R.string.proxy_clients_label), status.proxyClients.toString())
            }
            InfoRow(stringResource(R.string.throughput_label), "↓ ${formatRate(status.downRate)}  ↑ ${formatRate(status.upRate)}")
            InfoRow(stringResource(R.string.since_start_label), "↓ ${formatBytes(status.totalDown)}  ↑ ${formatBytes(status.totalUp)}")
        } else {
            // Starting would only stop again at the first usage check, so explain instead.
            Button(onClick = onStart, enabled = !limitReached, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_start))
            }
            if (limitReached) {
                Text(
                    stringResource(R.string.limit_reached_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Note(stringResource(R.string.not_running_hint))
            }
        }
    }
}

@Composable
private fun WifiCard(
    status: RelayStatus,
    settings: SettingsState,
    limitReached: Boolean,
    permissionDenied: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSettings: ((SettingsState) -> SettingsState) -> Unit,
    onIdleMinutes: (Int) -> Unit,
) {
    SectionCard(stringResource(R.string.wifi_title)) {
        when (status.wifiState) {
            WifiState.OFF, WifiState.FAILED -> {
                Button(onClick = onStart, enabled = !limitReached, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.wifi_start))
                }
                if (status.wifiState == WifiState.FAILED) Note(stringResource(R.string.wifi_failed, status.wifiError.orEmpty()))
                if (permissionDenied) Note(stringResource(R.string.wifi_permission_denied))
            }
            WifiState.STARTING -> {
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wifi_stop)) }
                Note(stringResource(R.string.wifi_starting))
            }
            WifiState.ON -> {
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wifi_stop)) }
                val group = status.wifiGroup
                if (group != null) {
                    val address = group.ownerAddress.hostAddress.orEmpty()
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            InfoRow(stringResource(R.string.wifi_ssid), group.ssid)
                            InfoRow(stringResource(R.string.wifi_password), group.passphrase)
                            InfoRow(stringResource(R.string.wifi_devices), status.wifiDevices.toString())
                            InfoRow(stringResource(R.string.wifi_host_address), "$address:${RelayService.RELAY_PORT}")
                            InfoRow(stringResource(R.string.wifi_proxy), "$address:${RelayService.PROXY_PORT}")
                            status.proxyPacUrl?.let { InfoRow(stringResource(R.string.wifi_pac), it) }
                        }
                    }
                }
            }
        }
        if (status.wifiState != WifiState.ON) {
            InfoRow(stringResource(R.string.wifi_ssid), settings.wifiName)
            InfoRow(stringResource(R.string.wifi_password), settings.wifiPassphrase)
        }
        var editing by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { editing = true }) { Text(stringResource(R.string.wifi_edit)) }
        if (editing) {
            WifiEditDialog(
                settings,
                onDismiss = { editing = false },
                onSave = { name, passphrase ->
                    onSettings { it.copy(wifiName = name, wifiPassphrase = passphrase) }
                    editing = false
                },
            )
        }
        Note(stringResource(R.string.wifi_password_note))
        Text(stringResource(R.string.wifi_idle), style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (minutes in listOf(5, 10, 30, 0)) {
                FilterChip(
                    selected = settings.wifiIdleMinutes == minutes,
                    onClick = { onIdleMinutes(minutes) },
                    label = { Text(if (minutes == 0) stringResource(R.string.wifi_idle_never) else stringResource(R.string.wifi_idle_minutes, minutes)) },
                )
            }
        }
        SwitchRow(stringResource(R.string.proxy_auth), settings.proxyAuth) { v -> onSettings { it.copy(proxyAuth = v) } }
        if (settings.proxyAuth) {
            OutlinedTextField(
                value = settings.proxyUser,
                onValueChange = { v -> onSettings { it.copy(proxyUser = v.trim()) } },
                label = { Text(stringResource(R.string.proxy_user)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.proxyPassword,
                onValueChange = { v -> onSettings { it.copy(proxyPassword = v) } },
                label = { Text(stringResource(R.string.proxy_password)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Note(stringResource(R.string.proxy_auth_note))
        }
    }
}

@Composable
private fun WifiEditDialog(settings: SettingsState, onDismiss: () -> Unit, onSave: (name: String, passphrase: String) -> Unit) {
    var suffix by rememberSaveable { mutableStateOf(settings.wifiName.removePrefix(WifiDirectController.NAME_PREFIX)) }
    var passphrase by rememberSaveable { mutableStateOf(settings.wifiPassphrase) }
    val name = WifiDirectController.NAME_PREFIX + suffix.trim()
    val nameOk = WifiDirectController.isValidName(name)
    val passphraseOk = WifiDirectController.isValidPassphrase(passphrase)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wifi_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = suffix,
                    onValueChange = { suffix = it },
                    label = { Text(stringResource(R.string.wifi_ssid)) },
                    prefix = { Text(WifiDirectController.NAME_PREFIX) },
                    supportingText = { Text(stringResource(R.string.wifi_ssid_rule)) },
                    isError = !nameOk,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text(stringResource(R.string.wifi_password)) },
                    supportingText = { Text(stringResource(R.string.wifi_password_rule)) },
                    isError = !passphraseOk,
                    singleLine = true,
                    // Shown in clear text, as in the card; the type keeps the keyboard from learning or correcting it.
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { passphrase = Settings.newPassphrase() }) { Text(stringResource(R.string.wifi_regenerate)) }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(name, passphrase) }, enabled = nameOk && passphraseOk) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun LimitField(label: String, valueMb: Long, onChange: (Long) -> Unit) {
    var text by remember(valueMb) { mutableStateOf(if (valueMb == 0L) "" else valueMb.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            text = v.filter(Char::isDigit).take(9)
            onChange(text.toLongOrNull() ?: 0L)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun UsageCard(usage: UsageSnapshot, settings: SettingsState, onSettings: ((SettingsState) -> SettingsState) -> Unit) {
    SectionCard(stringResource(R.string.usage_title)) {
        InfoRow(stringResource(R.string.usage_today), "${formatBytes(usage.today)}  (↓ ${formatBytes(usage.todayDown)} ↑ ${formatBytes(usage.todayUp)})")
        InfoRow(stringResource(R.string.usage_month), "${formatBytes(usage.month)}  (↓ ${formatBytes(usage.monthDown)} ↑ ${formatBytes(usage.monthUp)})")
        LimitField(stringResource(R.string.daily_limit), settings.dailyLimitMb) { v -> onSettings { it.copy(dailyLimitMb = v) } }
        LimitField(stringResource(R.string.monthly_limit), settings.monthlyLimitMb) { v -> onSettings { it.copy(monthlyLimitMb = v) } }
        SwitchRow(stringResource(R.string.auto_stop), settings.autoStop) { v -> onSettings { it.copy(autoStop = v) } }
    }
}

@Composable
private fun HostsCard(hosts: List<PairedHost>, onRemove: (String) -> Unit) {
    SectionCard(stringResource(R.string.hosts_title)) {
        if (hosts.isEmpty()) Note(stringResource(R.string.hosts_empty))
        for (host in hosts) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(host.name, style = MaterialTheme.typography.bodyMedium)
                    Note(stringResource(R.string.host_paired_on, DateFormat.getDateTimeInstance().format(Date(host.pairedAt))))
                }
                TextButton(onClick = { onRemove(host.clientId) }) { Text(stringResource(R.string.hosts_remove)) }
            }
        }
    }
}

@Composable
private fun ToolsCard(resumes: Int, settings: SettingsState, onSettings: ((SettingsState) -> SettingsState) -> Unit) {
    val context = LocalContext.current
    val exempt = remember(resumes) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }
    SectionCard(stringResource(R.string.tools_title)) {
        if (exempt) {
            Note(stringResource(R.string.battery_ok))
        } else {
            OutlinedButton(onClick = { requestBatteryExemption(context) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.battery_button))
            }
        }
        Note(stringResource(R.string.battery_note))
        OutlinedButton(onClick = { exportLog(context) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.export_logs))
        }
        TextButton(onClick = { context.app.logs.clear() }) { Text(stringResource(R.string.delete_logs)) }
        Note(stringResource(R.string.logs_note))
        SwitchRow(stringResource(R.string.verbose_logs), settings.verboseLog) { v -> onSettings { it.copy(verboseLog = v) } }
    }
}

@Composable
private fun PairingDialog(request: PairingRequest, onDecide: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.pair_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.pair_text, request.name, request.linkName))
                Text(
                    request.code,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { Button(onClick = { onDecide(true) }) { Text(stringResource(R.string.pair_allow)) } },
        dismissButton = { TextButton(onClick = { onDecide(false) }) { Text(stringResource(R.string.pair_deny)) } },
    )
}

private fun needsNotificationPermission(context: Context) =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

@SuppressLint("BatteryLife") // the relay must keep running with the screen off (FR-C2)
private fun requestBatteryExemption(context: Context) {
    val intent = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    context.startActivity(intent)
}

private fun exportLog(context: Context) {
    context.app.logs.export { file ->
        if (file == null) return@export
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.export", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_SUBJECT, "ATether diagnostics")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        ContextCompat.getMainExecutor(context).execute { context.startActivity(Intent.createChooser(send, null)) }
    }
}
