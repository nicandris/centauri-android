package app.centauri.remote

import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.tech.NfcA
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Writes an Elegoo Canvas spool tag: fill in the filament, then hold blank tags to the phone. NFC
 * reader mode stays on while the form is on screen, so several spools can be tagged in a row.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SpoolTagForm(start: SpoolTag, contentPadding: PaddingValues) {
    val ctx = LocalContext.current
    val activity = LocalActivity.current
    var tag by remember { mutableStateOf(start) }
    var color by remember { mutableStateOf("%06X".format(start.color)) }
    var minTemp by remember { mutableStateOf(start.minTemp.toString()) }
    var maxTemp by remember { mutableStateOf(start.maxTemp.toString()) }
    // null: waiting for a tag; true: the last tag was written; false: it failed.
    var written by remember { mutableStateOf<Boolean?>(null) }
    val min = minTemp.toIntOrNull()
    val max = maxTemp.toIntOrNull()
    val rgb = color.takeIf { it.length == 6 }?.toIntOrNull(16)
    val ready = if (rgb != null && min != null && max != null && min in 150..400 && max in min..400) {
        tag.copy(color = rgb, minTemp = min, maxTemp = max)
    } else null
    val edit = { t: SpoolTag -> tag = t; written = null }

    val adapter = remember { NfcAdapter.getDefaultAdapter(ctx) }
    var nfcOn by remember { mutableStateOf(adapter?.isEnabled == true) }
    LifecycleResumeEffect(adapter) {
        nfcOn = adapter?.isEnabled == true
        onPauseOrDispose {}
    }
    val current by rememberUpdatedState(ready)
    DisposableEffect(adapter, nfcOn, activity) {
        if (adapter != null && nfcOn && activity != null) {
            // Called on a binder thread, where blocking tag I/O is expected.
            adapter.enableReaderMode(activity, { t ->
                val data = current?.encode() ?: return@enableReaderMode
                written = runCatching { NfcA.get(t)!!.use { it.connect(); writeSpoolTag(data, it::transceive) } }.isSuccess
            }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
        }
        onDispose { if (adapter != null && nfcOn && activity != null) adapter.disableReaderMode(activity) }
    }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.spool_tag_write), style = MaterialTheme.typography.titleLarge)
        Picker(stringResource(R.string.spool_material), tag.family.name, TAG_MATERIALS.map { it.name }) {
            edit(SpoolTag.of(it, color = tag.color)); minTemp = TAG_MATERIALS[it].minTemp.toString(); maxTemp = TAG_MATERIALS[it].maxTemp.toString()
        }
        val subtypes = tag.family.subtypes.entries.toList()
        Picker(stringResource(R.string.tray_type), tag.name, subtypes.map { it.value }) { edit(tag.copy(subtype = subtypes[it].key)) }
        OutlinedTextField(
            color, { color = it.filter { c -> c.isLetterOrDigit() }.take(6).uppercase(); written = null },
            label = { Text(stringResource(R.string.tray_colour)) }, prefix = { Text("#") }, singleLine = true, isError = rgb == null,
            trailingIcon = { Box(Modifier.size(24.dp).clip(CircleShape).background(Color(0xFF000000 or (rgb ?: 0).toLong()))) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val number = KeyboardOptions(keyboardType = KeyboardType.Number)
            OutlinedTextField(
                minTemp, { minTemp = it.take(3); written = null }, Modifier.weight(1f), label = { Text(stringResource(R.string.spool_min_temp)) },
                singleLine = true, keyboardOptions = number, isError = ready == null && rgb != null,
            )
            OutlinedTextField(
                maxTemp, { maxTemp = it.take(3); written = null }, Modifier.weight(1f), label = { Text(stringResource(R.string.spool_max_temp)) },
                singleLine = true, keyboardOptions = number, isError = ready == null && rgb != null,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SpoolTag.WEIGHTS.forEach { g -> FilterChip(tag.grams == g, { edit(tag.copy(grams = g)) }, { Text(stringResource(R.string.spool_grams, g)) }) }
        }
        val status = when {
            adapter == null -> R.string.spool_no_nfc
            !nfcOn -> R.string.spool_nfc_off
            ready == null -> R.string.spool_fix
            written == true -> R.string.spool_written
            written == false -> R.string.spool_failed
            else -> R.string.spool_hold
        }
        Text(
            stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge,
            color = if (written == false || ready == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        if (adapter != null && !nfcOn) {
            TextButton({ ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }) { Text(stringResource(R.string.spool_nfc_settings)) }
        }
    }
}

/** [SpoolTagForm] in a bottom sheet, from a tray's details or from Settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpoolTagSheet(start: SpoolTag, onDismiss: () -> Unit) =
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SpoolTagForm(start, PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp))
    }

/** A labelled row that opens a menu of [options]; [onPick] gets the chosen index. */
@Composable
private fun Picker(label: String, value: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(value) }, overlineContent = { Text(label) },
            modifier = Modifier.clickable(role = Role.DropdownList) { open = true },
        )
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem({ Text(o) }, { open = false; onPick(i) }) }
        }
    }
}
