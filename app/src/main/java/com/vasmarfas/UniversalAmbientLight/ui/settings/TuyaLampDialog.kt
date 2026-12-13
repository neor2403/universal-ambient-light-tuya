package com.vasmarfas.UniversalAmbientLight.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vasmarfas.UniversalAmbientLight.R
import com.vasmarfas.UniversalAmbientLight.common.network.TuyaClient
import com.vasmarfas.UniversalAmbientLight.common.network.TuyaCloud
import com.vasmarfas.UniversalAmbientLight.common.util.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ajout d’une lampe Tuya : les appareils et leurs clés locales viennent du projet
 * Tuya IoT de l’utilisateur, l’adresse IP de la découverte sur le réseau (ou de la
 * saisie). Produit la ligne `ip|deviceId|localKey|version|segments`.
 */
@Composable
internal fun TuyaLampDialog(
    prefs: Preferences,
    onAdd: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var accessId by remember {
        mutableStateOf(prefs.getString(R.string.pref_key_tuya_cloud_id, "").orEmpty())
    }
    var accessSecret by remember {
        mutableStateOf(prefs.getString(R.string.pref_key_tuya_cloud_secret, "").orEmpty())
    }
    var region by remember {
        mutableStateOf(prefs.getString(R.string.pref_key_tuya_cloud_region, "eu").orEmpty())
    }
    var devices by remember { mutableStateOf(listOf<TuyaCloud.Device>()) }
    var selected by remember { mutableStateOf<TuyaCloud.Device?>(null) }
    var ip by remember { mutableStateOf("") }
    var version by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tuya_lamp_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = stringResource(R.string.tuya_lamp_cloud_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = accessId,
                    onValueChange = { accessId = it },
                    label = { Text(stringResource(R.string.tuya_cloud_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = accessSecret,
                    onValueChange = { accessSecret = it },
                    label = { Text(stringResource(R.string.tuya_cloud_secret)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = region,
                    onValueChange = { region = it },
                    label = { Text(stringResource(R.string.tuya_cloud_region)) },
                    singleLine = true,
                    modifier = Modifier.width(240.dp),
                )
                TextButton(
                    enabled = accessId.isNotBlank() && accessSecret.isNotBlank() && !loading,
                    onClick = {
                        scope.launch {
                            loading = true
                            error = null
                            try {
                                val list = withContext(Dispatchers.IO) {
                                    TuyaCloud.devices(
                                        accessId.trim(), accessSecret.trim(), region.trim()
                                    )
                                }
                                devices = list
                                prefs.putString(R.string.pref_key_tuya_cloud_id, accessId.trim())
                                prefs.putString(
                                    R.string.pref_key_tuya_cloud_secret, accessSecret.trim()
                                )
                                prefs.putString(
                                    R.string.pref_key_tuya_cloud_region, region.trim()
                                )
                            } catch (e: Exception) {
                                error = e.message ?: e.javaClass.simpleName
                            } finally {
                                loading = false
                            }
                        }
                    }
                ) {
                    Text(
                        stringResource(
                            if (loading) R.string.tuya_cloud_loading else R.string.tuya_cloud_fetch
                        )
                    )
                }
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                    items(devices, key = { it.id }) { device ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selected = device
                                    // The cloud reports the public address, only a private one is useful
                                    ip = device.ip.takeIf { isPrivateAddress(it) }.orEmpty()
                                    version = device.version
                                }
                                .padding(vertical = 6.dp)
                        ) {
                            Text(
                                text = device.name.ifEmpty { device.id },
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (selected?.id == device.id) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = "${device.id} · ${device.version.ifEmpty { "?" }} · " +
                                        device.ip.ifEmpty { stringResource(R.string.tuya_ip_unknown) },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                selected?.let { device ->
                    Row {
                        OutlinedTextField(
                            value = ip,
                            onValueChange = { ip = it },
                            label = { Text(stringResource(R.string.tuya_lamp_ip)) },
                            singleLine = true,
                            modifier = Modifier.width(260.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(
                            value = version,
                            onValueChange = { version = it },
                            label = { Text(stringResource(R.string.tuya_lamp_version)) },
                            singleLine = true,
                            modifier = Modifier.width(120.dp),
                        )
                        TextButton(
                            enabled = !searching,
                            onClick = {
                                scope.launch {
                                    searching = true
                                    error = null
                                    try {
                                        val found = withContext(Dispatchers.IO) {
                                            TuyaClient.discover()
                                        }
                                        val match = found.firstOrNull { it.deviceId == device.id }
                                            ?: found.firstOrNull()
                                        if (match != null) {
                                            ip = match.host
                                            if (match.version.isNotEmpty()) {
                                                version = match.version
                                            }
                                        }
                                    } catch (e: Exception) {
                                        error = e.message ?: e.javaClass.simpleName
                                    } finally {
                                        searching = false
                                    }
                                }
                            }
                        ) {
                            Text(
                                stringResource(
                                    if (searching) R.string.tuya_searching else R.string.tuya_search
                                )
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.tuya_lamp_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            val device = selected
            TextButton(
                enabled = device != null && ip.isNotBlank() && device.localKey.isNotBlank(),
                onClick = {
                    if (device == null) return@TextButton
                    onAdd(
                        "${ip.trim()}|${device.id}|${device.localKey}|" +
                                "${version.ifEmpty { "3.3" }}|segments"
                    )
                }
            ) {
                Text(stringResource(R.string.lamps_manual_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/** 10.x.x.x, 172.16-31.x.x, 192.168.x.x and 169.254.x.x: the addresses that can be reached on the LAN. */
private fun isPrivateAddress(address: String): Boolean = when {
    address.startsWith("10.") || address.startsWith("192.168.") -> true
    address.startsWith("169.254.") -> true
    address.startsWith("172.") -> {
        val second = address.split('.').getOrNull(1)?.toIntOrNull() ?: 0
        second in 16..31
    }
    else -> false
}
