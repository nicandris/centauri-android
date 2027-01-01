package app.centauri.remote

import android.content.res.Resources
import android.nfc.NfcAdapter
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.roundToInt

/** The spool manager to talk to; null while the lab is off or it isn't set up. */
@Composable
fun rememberSpoolServer(): SpoolServer? {
    val labs by Hub.labs.collectAsStateWithLifecycle()
    val settings by Hub.spoolServer.collectAsStateWithLifecycle()
    val on = Lab.SPOOL_SERVER in labs
    return remember(on, settings) { if (on) settings.server(Hub.http) else null }
}

private fun Resources.serverError(e: IOException, provider: SpoolProvider): String = when {
    e is TagTakenException -> getString(R.string.stock_taken, provider.label)
    e is TagsFullException -> getString(R.string.stock_tags_full, provider.label)
    e !is SpoolServerException -> getString(R.string.stock_unreachable, provider.label)
    e.blocked -> getString(R.string.stock_blocked, provider.label)
    e.denied -> getString(if (provider == SpoolProvider.FILAMAN) R.string.stock_key_refused else R.string.stock_login, provider.label)
    else -> e.reason?.let { getString(R.string.stock_refused, provider.label, it) } ?: getString(R.string.stock_error, provider.label, e.code)
}

/** Settings' row for the lab: the server in use; a tap opens its settings. */
@Composable
fun SpoolServerRow() {
    val settings by Hub.spoolServer.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    ListItem(
        supportingContent = {
            Text(if (settings.server(Hub.http) == null) stringResource(R.string.stock_not_set) else "${settings.provider.label} · ${settings.url}")
        },
        modifier = Modifier.clickable(role = Role.Button) { open = true },
    ) { Text(stringResource(R.string.lab_stock_title)) }
    if (open) SpoolServerSettingsSheet(settings) { open = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpoolServerSettingsSheet(start: SpoolServerSettings, onDismiss: () -> Unit) {
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var edited by remember { mutableStateOf(start) }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf<Job?>(null) }
    // A change makes the last test, or one still running, say nothing about what's on screen.
    val edit = { s: SpoolServerSettings ->
        testing?.cancel()
        testing = null
        result = null
        edited = s
    }
    val filaman = edited.provider == SpoolProvider.FILAMAN
    val key = rememberTextFieldState(start.filamanKey)
    LaunchedEffect(key.text.toString()) { edit(edited) }
    fun clean(s: SpoolServerSettings) = s.copy(
        spoolmanUrl = serverUrl(s.spoolmanUrl).orEmpty(), filamanUrl = serverUrl(s.filamanUrl).orEmpty(), storage = s.storage.trim(),
        // Header values must be plain visible ASCII; a pasted key can bring a line break along.
        filamanKey = key.text.filter { it in '!'..'~' }.toString(),
    )
    val bad = edited.url.isNotBlank() && serverUrl(edited.url) == null
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.lab_stock_title), style = MaterialTheme.typography.titleLarge)
            Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpoolProvider.entries.forEach { p -> FilterChip(edited.provider == p, { edit(edited.copy(provider = p)) }, { Text(p.label) }) }
            }
            OutlinedTextField(
                edited.url, { edit(if (filaman) edited.copy(filamanUrl = it) else edited.copy(spoolmanUrl = it)) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.stock_address)) }, placeholder = { Text(edited.provider.example) },
                singleLine = true, isError = bad, supportingText = if (bad) ({ Text(stringResource(R.string.stock_address_bad)) }) else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            if (filaman) OutlinedSecureTextField(
                key, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.stock_key)) },
                supportingText = { Text(stringResource(R.string.stock_key_hint)) },
            )
            val server = clean(edited).server(Hub.http)
            OutlinedButton(
                {
                    testing = scope.launch {
                        result = try {
                            val n = server!!.spools().size
                            res.getQuantityString(R.plurals.stock_ok, n, server.provider.label, n)
                        } catch (e: IOException) {
                            res.serverError(e, edited.provider)
                        }
                        testing = null
                    }
                },
                enabled = server != null && testing == null,
            ) { Text(stringResource(R.string.stock_test)) }
            result?.let { Status(it) }
            if (!filaman) {
                Text(stringResource(R.string.stock_link_to), style = MaterialTheme.typography.titleSmall)
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!edited.linkFilament, { edited = edited.copy(linkFilament = false) }, { Text(stringResource(R.string.stock_link_spool)) })
                    FilterChip(edited.linkFilament, { edited = edited.copy(linkFilament = true) }, { Text(stringResource(R.string.stock_link_filament)) })
                }
            }
            OutlinedTextField(
                edited.storage, { edited = edited.copy(storage = it.take(64)) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.stock_storage)) }, singleLine = true,
                supportingText = { Text(stringResource(if (filaman) R.string.stock_slots else R.string.stock_locations, edited.provider.label)) },
            )
            Button({ Hub.setSpoolServer(clean(edited)); onDismiss() }, Modifier.align(Alignment.End), enabled = !bad) {
                Text(stringResource(R.string.stock_save))
            }
        }
    }
}

/** Feedback inside a sheet, where a snackbar would be hidden; TalkBack reads it out. */
@Composable
private fun Status(text: String) =
    Text(text, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun StockSpool.facts() = listOfNotNull(
    "#$id", remaining?.let { stringResource(R.string.stock_left, it.roundToInt()) }, location.ifEmpty { null },
).joinToString(" · ")

@Composable
private fun SpoolRow(s: StockSpool, modifier: Modifier = Modifier) = ListItem(
    leadingContent = {
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(s.color?.let { Color(0xFF000000 or it.toLong()) } ?: Color.Transparent)
                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
        )
    },
    supportingContent = { Text(s.facts()) },
    modifier = modifier, colors = ListItemDefaults.colors(containerColor = Color.Transparent), // takes the sheet's own
) { Text(s.title.ifEmpty { "#${s.id}" }) }

/** Choose one of the server's spools: search, tap, or hold a linked sticker to the phone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpoolPicker(api: SpoolServer, title: String, onDismiss: () -> Unit, onPick: (StockSpool) -> Unit) {
    val res = LocalResources.current
    val activity = LocalActivity.current
    val ctx = LocalContext.current
    val adapter = remember { NfcAdapter.getDefaultAdapter(ctx)?.takeIf { it.isEnabled } }
    var spools by remember { mutableStateOf<List<StockSpool>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    // The filament a scanned sticker stands for, when several spools have it.
    var only by remember { mutableStateOf<Set<Int>?>(null) }
    LaunchedEffect(api, attempt) {
        failed = false
        message = null
        try {
            spools = api.spools().sortedBy { it.title.lowercase() }
        } catch (e: IOException) {
            failed = true
            message = res.serverError(e, api.provider)
        }
    }
    val scanned by rememberUpdatedState { id: ByteArray ->
        val all = spools
        val uid = tagUid(id)
        val found = if (all != null && uid != null) all.withTag(uid) else emptyList()
        when {
            all == null -> {}
            found.size == 1 -> onPick(found.single())
            found.isEmpty() -> message = res.getString(if (uid == null) R.string.stock_random_tag else R.string.stock_unknown_tag, api.provider.label)
            else -> {
                query = ""
                only = found.map { it.id }.toSet()
                message = res.getString(R.string.stock_several)
            }
        }
    }
    // Outside the sheet's own composition, so it lets go of the reader before the form behind it takes it back.
    DisposableEffect(adapter, activity) {
        if (adapter != null && activity != null) adapter.enableReaderMode(
            activity, { t -> activity.runOnUiThread { scanned(t.id) } },
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null,
        )
        onDispose { if (adapter != null && activity != null) adapter.disableReaderMode(activity) }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(
                query, { query = it; only = null; message = null }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.search)) }, singleLine = true, enabled = spools != null,
            )
            if (adapter != null) Text(
                stringResource(R.string.stock_scan_hint), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            message?.let { Status(it) }
            if (failed) TextButton({ attempt++ }) { Text(stringResource(R.string.retry)) }
        }
        val all = spools
        if (all == null) {
            if (!failed) Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Spinner(Modifier.size(32.dp), title, 3.dp) }
            return@ModalBottomSheet
        }
        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        val shown = all.filter { s ->
            val text = "${s.title} #${s.id} ${s.location}".lowercase()
            only?.contains(s.id) ?: words.all { it in text }
        }
        if (shown.isEmpty()) Text(stringResource(R.string.stock_no_match), Modifier.padding(24.dp))
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            items(shown, key = { it.id }) { s -> SpoolRow(s, Modifier.clickable(role = Role.Button) { onPick(s) }) }
        }
    }
}

/** In a tray's details: the spool the server has there, and a button to put another one in. */
@Composable
fun TraySpool(api: SpoolServer, tray: Tray) {
    val res = LocalResources.current
    val settings by Hub.spoolServer.collectAsStateWithLifecycle()
    var here by remember { mutableStateOf<List<StockSpool>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(api, busy) {
        if (busy) return@LaunchedEffect
        try {
            here = api.inTray(tray)
        } catch (e: IOException) {
            message = res.serverError(e, api.provider)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.stock_in_tray, api.provider.label), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        here?.forEach { SpoolRow(it) }
        if (here?.isEmpty() == true) Text(stringResource(R.string.stock_none), style = MaterialTheme.typography.bodyLarge)
        message?.let { Status(it) }
        OutlinedButton({ picking = true }, enabled = !busy) { Text(stringResource(R.string.stock_choose)) }
    }
    if (picking) SpoolPicker(api, stringResource(R.string.stock_choose_for, tray.label), onDismiss = { picking = false }) { s ->
        picking = false
        busy = true
        message = null
        // Process-wide: leaving the sheet halfway must not leave two spools in the tray.
        Hub.scope.launch {
            message = try {
                val out = api.place(s, tray, settings.storage)
                (listOf(res.getString(R.string.stock_placed, s.title, tray.label)) +
                    out.map { res.getString(R.string.stock_taken_out, it.title, settings.storage) }).joinToString("\n")
            } catch (e: IOException) {
                res.serverError(e, api.provider)
            }
            busy = false
        }
    }
}

/** The tag form's spool manager side: the chosen spool, and linking the tags that are written or scanned to it. */
class StickerLink(val api: SpoolServer, private val res: Resources) {
    var spool by mutableStateOf<StockSpool?>(null)
        private set
    /** The next tag is linked as it is, without writing it: a spool's own tag is locked. */
    var scanning by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    /** A tag something else holds, with that holder: offered to move. */
    var taken by mutableStateOf<Pair<String, TagTarget>?>(null)
        private set

    fun choose(s: StockSpool?) {
        spool = s
        stop()
    }

    fun say(text: String) { message = text }

    fun scan() {
        stop()
        scanning = true
    }

    fun stop() {
        scanning = false
        message = null
        taken = null
    }

    /** A tag was written, or scanned to link it; called on the NFC thread. */
    fun scanned(id: ByteArray) {
        if (spool == null) return
        stop()
        val uid = tagUid(id)
        if (uid == null) message = res.getString(R.string.stock_random_tag) else link(uid)
    }

    fun link(uid: String, from: TagTarget? = null) {
        val s = spool ?: return
        val filament = Hub.spoolServer.value.linksFilament
        taken = null
        Hub.scope.launch {
            message = try {
                api.link(uid, TagTarget(filament, if (filament) s.filamentId else s.id), from)
                res.getString(R.string.stock_linked, api.provider.label)
            } catch (e: IOException) {
                taken = (e as? TagTakenException)?.holder?.let { uid to it }
                res.serverError(e, api.provider)
            }
        }
    }
}

/** [onScan] runs as scanning starts, so the form stops waiting for a tag to write or copy. */
@Composable
fun StickerLinkCard(link: StickerLink, canScan: Boolean, onPick: () -> Unit, onScan: () -> Unit) {
    val settings by Hub.spoolServer.collectAsStateWithLifecycle()
    Column {
        OutlinedButton(onPick, Modifier.fillMaxWidth()) { Text(stringResource(R.string.stock_fill, link.api.provider.label)) }
        link.spool?.let { s ->
            SpoolRow(s)
            Text(
                stringResource(if (settings.linksFilament) R.string.stock_links_filament else R.string.stock_links_spool, link.api.provider.label),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canScan) TextButton({ if (link.scanning) link.stop() else { onScan(); link.scan() } }) {
                Text(stringResource(if (link.scanning) R.string.cancel else R.string.stock_link_only))
            }
            TextButton({ link.choose(null) }) { Text(stringResource(R.string.stock_clear)) }
        }
        (if (link.scanning) stringResource(R.string.stock_link_hold) else link.message)?.let { Status(it) }
        link.taken?.let { (uid, holder) -> TextButton({ link.link(uid, holder) }) { Text(stringResource(R.string.stock_move)) } }
    }
}
