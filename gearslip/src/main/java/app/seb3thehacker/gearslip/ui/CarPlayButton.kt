package app.seb3thehacker.gearslip.ui

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.gearslip.carplay.Iap2WirelessSession
import app.seb3thehacker.gearslip.R
import app.seb3thehacker.gearslip.carplay.CarPlayConnection
import app.seb3thehacker.gearslip.carplay.CarPlayPreferences
import app.seb3thehacker.gearslip.wireless.WirelessLink

/** The successful PoC's setup, inside Gearslip. CarPlay is always selected explicitly. */
@Composable
internal fun CarPlayButton() {
    val context = LocalContext.current
    val preferences = remember { CarPlayPreferences(context) }
    val busy by CarPlayConnection.active.collectAsState()
    var devices by remember { mutableStateOf<List<BluetoothDevice>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var phone by remember { mutableStateOf(preferences.phoneAddress) }
    var error by remember { mutableStateOf<String?>(null) }
    val permissions = remember {
        buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.toTypedArray()
    }
    fun granted() = permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    fun choose() {
        devices = WirelessLink.pairedDevices(context)
        selected = null
        error = null
    }
    val denied = stringResource(R.string.carplay_permissions)
    val invalidAddress = stringResource(R.string.carplay_invalid_address)
    val wifiOff = stringResource(R.string.wireless_wifi_off_body)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted()) choose() else error = denied
    }
    FilledTonalButton(
        enabled = !busy,
        onClick = { if (granted()) choose() else ask.launch(permissions) },
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).height(56.dp),
    ) { Text(stringResource(R.string.carplay_connect)) }
    error?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

    devices?.let { paired ->
        AlertDialog(
            onDismissRequest = { devices = null },
            title = { Text(stringResource(R.string.carplay_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.carplay_instructions))
                    if (paired.isEmpty()) Text(stringResource(R.string.wireless_none_paired))
                    paired.forEach { device ->
                        @android.annotation.SuppressLint("MissingPermission")
                        val address = device.address
                        Row(Modifier.fillMaxWidth().clickable { selected = address }, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected == address, onClick = { selected = address })
                            Text(WirelessLink.name(device))
                        }
                    }
                    OutlinedTextField(
                        value = phone, onValueChange = { phone = it; error = null }, singleLine = true,
                        label = { Text(stringResource(R.string.carplay_phone_address)) },
                        placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.carplay_address_help), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.carplay_bluetooth_audio), style = MaterialTheme.typography.bodySmall)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }) {
                        Text(stringResource(R.string.bluetooth_settings))
                    }
                    TextButton(onClick = { devices = WirelessLink.pairedDevices(context) }) {
                        Text(stringResource(R.string.carplay_refresh))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = selected != null && !busy, onClick = {
                    val address = runCatching { Iap2WirelessSession.validateBluetoothMac(phone.trim()) }.getOrNull()
                    val wifi = context.getSystemService(WifiManager::class.java)
                    when {
                        address == null -> error = invalidAddress
                        wifi?.isWifiEnabled != true -> error = wifiOff
                        else -> {
                            preferences.phoneAddress = address
                            CarPlayConnection.connect?.invoke(requireNotNull(selected), address)
                            devices = null
                        }
                    }
                }) { Text(stringResource(R.string.carplay_connect)) }
            },
            dismissButton = { TextButton(onClick = { devices = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
