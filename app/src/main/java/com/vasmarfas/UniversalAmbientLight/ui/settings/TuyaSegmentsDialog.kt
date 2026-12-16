package com.vasmarfas.UniversalAmbientLight.ui.settings

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vasmarfas.UniversalAmbientLight.R
import com.vasmarfas.UniversalAmbientLight.common.network.HomeAssistantLamp
import com.vasmarfas.UniversalAmbientLight.common.network.TuyaClient
import com.vasmarfas.UniversalAmbientLight.common.util.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val TAG = "TuyaSegmentsDialog"

/**
 * Réglage du nombre de segments par côté d’une bande Tuya, avec aperçu en direct sur la
 * bande : gauche en rouge, haut en vert, droite en bleu.
 */
@Composable
internal fun TuyaSegmentsPreference(prefs: Preferences, lampsSpec: String) {
    var show by remember { mutableStateOf(false) }
    val saved = prefs.getString(R.string.pref_key_tuya_segments, "").orEmpty()
    ClickablePreference(
        title = stringResource(R.string.pref_title_tuya_segments),
        summary = if (saved.isBlank()) {
            stringResource(R.string.pref_summary_tuya_segments_default)
        } else {
            stringResource(R.string.pref_summary_tuya_segments, saved)
        },
        onClick = { show = true },
    )
    if (show) {
        TuyaSegmentsDialog(
            prefs = prefs,
            lampsSpec = lampsSpec,
            initial = saved,
            onSave = { prefs.putString(R.string.pref_key_tuya_segments, it) },
            onDismiss = { show = false },
        )
    }
}

@Composable
internal fun TuyaSegmentsDialog(
    prefs: Preferences,
    lampsSpec: String,
    initial: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val lamp = remember(lampsSpec) {
        HomeAssistantLamp.parseList(lampsSpec).firstOrNull()?.entityId
    }
    val start = remember(initial) {
        initial.split(',').mapNotNull { it.trim().toIntOrNull() }
    }
    var left by remember { mutableStateOf((start.getOrNull(0) ?: 6).toString()) }
    var top by remember { mutableStateOf((start.getOrNull(1) ?: 8).toString()) }
    var right by remember { mutableStateOf((start.getOrNull(2) ?: 4).toString()) }
    // Champ sélectionné : 0 gauche, 1 haut, 2 droite, null aucun
    var focused by remember { mutableStateOf<Int?>(null) }

    val counts = listOf(left, top, right).mapNotNull { it.toIntOrNull() }
    val distribution = counts.takeIf {
        it.size == 3 && it.all { count -> count >= 0 } && it.sum() <= 20
    }?.toIntArray()

    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        )
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycleOwner.lifecycle.currentState
                .isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Tant que le dialogue est réellement à l'écran, on renouvelle le verrou de
    // l'aperçu : s'il disparaît sans être disposé (app en arrière-plan), le verrou
    // expire seul et l'ambilight reprend la main au lieu de rester figé.
    LaunchedEffect(resumed) {
        if (!resumed) return@LaunchedEffect
        while (true) {
            TuyaClient.previewActive = true
            delay(1000)
        }
    }

    // Aperçu en direct : l'ambilight est mis en pause, puis la bande suit la saisie
    LaunchedEffect(distribution?.joinToString(","), lamp, focused, resumed) {
        if (!resumed) return@LaunchedEffect
        val target = lamp ?: return@LaunchedEffect
        val dist = distribution ?: return@LaunchedEffect
        TuyaClient.previewActive = true
        // Laisse la dernière trame de l'ambilight partir avant de peindre l'aperçu
        delay(600)
        withContext(Dispatchers.IO) {
            runCatching { TuyaClient.preview(target, dist, focused) }
                .onFailure { Log.w(TAG, "Preview failed: ${it.message}") }
        }
    }

    // À la fermeture, l'ambilight reprend son flux normal
    DisposableEffect(Unit) {
        onDispose { TuyaClient.previewActive = false }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tuya_segments_title)) },
        text = {
            Column {
                if (lamp == null) {
                    Text(stringResource(R.string.tuya_segments_no_lamp))
                } else {
                    Text(
                        text = stringResource(R.string.tuya_segments_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        SegmentField(left, { left = it }, R.string.tuya_segments_left) {
                            focused = if (it) 0 else null
                        }
                        Spacer(Modifier.width(8.dp))
                        SegmentField(top, { top = it }, R.string.tuya_segments_top) {
                            focused = if (it) 1 else null
                        }
                        Spacer(Modifier.width(8.dp))
                        SegmentField(right, { right = it }, R.string.tuya_segments_right) {
                            focused = if (it) 2 else null
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = distribution != null && lamp != null,
                onClick = {
                    distribution?.let { onSave("${it[0]},${it[1]},${it[2]}") }
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun SegmentField(
    value: String,
    onChange: (String) -> Unit,
    labelRes: Int,
    onFocusChange: (Boolean) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() }.take(2)) },
        modifier = Modifier
            .width(96.dp)
            .onFocusChanged { onFocusChange(it.isFocused) },
        singleLine = true,
        label = { Text(stringResource(labelRes)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
