package app.centauri.remote

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.nfc.NfcAdapter
import android.nfc.tech.NfcA
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SliderState
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.cos
import kotlin.math.sin

// The form survives process death and the configuration changes the activity doesn't handle itself.
private val SpoolTagSaver = listSaver<SpoolTag, Int>(
    save = { listOf(it.material, it.subtype, it.color, it.minTemp, it.maxTemp, it.grams) },
    restore = { SpoolTag(it[0], it[1], it[2], it[3], it[4], it[5]) },
)

/** A few common filament colours; the hex field takes any other. */
private val SWATCHES = listOf(0xFFFFFF, 0x111111, 0x808080, 0xE2231A, 0xFF3700, 0xFFD400, 0x1FA64A, 0x2F6FB5, 0x8A3FD1, 0xF4A6C6)

private enum class TagWrite { Idle, Armed, Written, Failed }

/**
 * Writes an Elegoo Canvas spool tag: fill in the filament, tap the spool, hold a blank tag to the phone.
 * One tap writes one tag, so a tag that happens to come near the phone is never overwritten.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SpoolTagForm(start: SpoolTag, contentPadding: PaddingValues) {
    val ctx = LocalContext.current
    val activity = LocalActivity.current
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    val haptic = LocalHapticFeedback.current
    var tag by rememberSaveable(stateSaver = SpoolTagSaver) { mutableStateOf(start) }
    var color by rememberSaveable { mutableStateOf("%06X".format(start.color)) }
    var minTemp by rememberSaveable { mutableStateOf(start.minTemp.toString()) }
    var maxTemp by rememberSaveable { mutableStateOf(start.maxTemp.toString()) }
    // Set by a tap on the spool, cleared once a tag has been written or has failed.
    var armed by remember { mutableStateOf(false) }
    // null: nothing written since the last change; true: the last tag was written; false: it failed.
    var written by remember { mutableStateOf<Boolean?>(null) }
    // Why the last write failed, shown under the failure text: a tag that won't take the write says what it did.
    var failure by remember { mutableStateOf<String?>(null) }
    // Set by "Copy a tag": the next tag is read into the form instead of written. [copied] says how that went.
    var reading by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<Boolean?>(null) }
    // Tags written since the form opened: the status counts them, so a second success doesn't look like the first.
    var count by rememberSaveable { mutableIntStateOf(0) }
    // The spool manager lab: the spool the form was filled in from, which written tags are linked to.
    val server = rememberSpoolServer()
    val link = remember(server) { server?.let { StickerLink(it, res) } }
    var picking by remember { mutableStateOf(false) }
    val fill = { t: SpoolTag ->
        tag = t
        color = "%06X".format(t.color)
        minTemp = t.minTemp.toString()
        maxTemp = t.maxTemp.toString()
    }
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
    val canWrite = adapter != null && nfcOn && ready != null
    LaunchedEffect(canWrite) { if (!canWrite) armed = false }
    val current by rememberUpdatedState(ready)
    DisposableEffect(adapter, nfcOn, activity, link, picking) {
        // The spool picker reads stickers itself while it's open.
        if (adapter != null && nfcOn && activity != null && !picking) {
            // Reader mode stays on while the form shows, so a tag near the phone doesn't open another app.
            // Called on a binder thread, where blocking tag I/O is expected.
            adapter.enableReaderMode(activity, { t ->
                if (link?.scanning == true) {
                    link.scanned(t.id)
                    activity.runOnUiThread { haptic.performHapticFeedback(HapticFeedbackType.Confirm) }
                    return@enableReaderMode
                }
                if (reading) {
                    val got = runCatching { NfcA.get(t)!!.use { it.connect(); SpoolTag.decode(readSpoolTag(it::transceive)) } }.getOrNull()
                    if (got != null) fill(got)
                    copied = got != null
                    reading = false
                    activity.runOnUiThread { haptic.performHapticFeedback(if (got != null) HapticFeedbackType.Confirm else HapticFeedbackType.Reject) }
                    return@enableReaderMode
                }
                if (!armed) return@enableReaderMode
                val data = current?.encode() ?: return@enableReaderMode
                val result = runCatching { NfcA.get(t)!!.use { it.connect(); writeSpoolTag(data, it::transceive) } }
                val ok = result.isSuccess
                failure = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                if (ok) {
                    count++
                    link?.scanned(t.id)
                }
                written = ok
                armed = false
                activity.runOnUiThread { haptic.performHapticFeedback(if (ok) HapticFeedbackType.Confirm else HapticFeedbackType.Reject) }
            }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null)
        }
        onDispose { if (adapter != null && nfcOn && activity != null && !picking) adapter.disableReaderMode(activity) }
    }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.spool_tag_write), style = MaterialTheme.typography.titleLarge)
        val shown = tag.copy(color = rgb ?: tag.color, minTemp = min ?: tag.minTemp, maxTemp = max ?: tag.maxTemp)
        val state = when {
            armed || reading -> TagWrite.Armed
            written == true -> TagWrite.Written
            written == false -> TagWrite.Failed
            else -> TagWrite.Idle
        }
        val description = stringResource(R.string.spool_desc, shown.name, "%06X".format(shown.color), shown.grams)
        Spool(
            shown, state,
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 280.dp).fillMaxWidth(0.8f).aspectRatio(1f)
                .clip(CircleShape)
                .clickable(
                    enabled = canWrite, role = Role.Button,
                    onClickLabel = stringResource(if (armed) android.R.string.cancel else R.string.spool_tag_write),
                ) { armed = !armed; written = null; reading = false; copied = null; link?.stop() }
                .semantics { contentDescription = description },
        )
        val status = when {
            adapter == null -> R.string.spool_no_nfc
            !nfcOn -> R.string.spool_nfc_off
            ready == null -> R.string.spool_fix
            reading -> R.string.spool_read_hold
            armed -> R.string.spool_hold
            copied == true -> R.string.spool_copied
            copied == false -> R.string.spool_read_failed
            written == true -> R.string.spool_written
            written == false -> R.string.spool_failed
            else -> R.string.spool_tap
        }
        Text(
            when (status) {
                R.string.spool_written -> stringResource(status, count)
                R.string.spool_failed -> stringResource(status) + failure?.let { "\n($it)" }.orEmpty()
                else -> stringResource(status)
            },
            Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = if (written == false || copied == false || ready == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        if (adapter != null && nfcOn) {
            TextButton({ reading = !reading; armed = false; written = null; copied = null; link?.stop() }, Modifier.align(Alignment.CenterHorizontally)) {
                Text(stringResource(if (reading) android.R.string.cancel else R.string.spool_copy))
            }
        }
        if (adapter != null && !nfcOn) {
            TextButton({
                try {
                    ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    snack.say(res.getString(R.string.no_app))
                }
            }, Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.spool_nfc_settings)) }
        }
        link?.let { StickerLinkCard(it, canScan = adapter != null && nfcOn, onPick = { picking = true }) { armed = false; reading = false; written = null; copied = null } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Picker(stringResource(R.string.spool_material), tag.family.name, TAG_MATERIALS.map { it.name }, Modifier.weight(1f)) {
                edit(SpoolTag.of(it, color = tag.color)); minTemp = TAG_MATERIALS[it].minTemp.toString(); maxTemp = TAG_MATERIALS[it].maxTemp.toString()
            }
            val subtypes = tag.family.subtypes.entries.toList()
            Picker(stringResource(R.string.tray_type), tag.name, subtypes.map { it.value }, Modifier.weight(1f)) { edit(tag.copy(subtype = subtypes[it].key)) }
        }
        // The colour the form opened with (a tray's own) comes first.
        FlowRow(Modifier.selectableGroup()) {
            (listOf(start.color) + SWATCHES).distinct().forEach { c ->
                val hex = "%06X".format(c)
                val on = color == hex
                Box(
                    Modifier.minimumInteractiveComponentSize()
                        .selectable(on, role = Role.RadioButton) { color = hex; written = null }
                        .semantics { contentDescription = "#$hex" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(36.dp)
                            .border(3.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape)
                            .padding(5.dp).clip(CircleShape).background(Color(0xFF000000 or c.toLong()))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                    )
                }
            }
        }
        ColorTools(rgb ?: tag.color) { color = "%06X".format(it); written = null }
        OutlinedTextField(
            color, { color = it.filter { c -> c.isLetterOrDigit() }.take(6).uppercase(); written = null }, Modifier.fillMaxWidth(),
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
    }
    if (link != null && picking) SpoolPicker(link.api, stringResource(R.string.stock_fill, link.api.provider.label), onDismiss = { picking = false }) { s ->
        picking = false
        armed = false
        written = null
        copied = null
        link.choose(s)
        val t = s.toTag()
        if (t != null) fill(t) else link.say(res.getString(R.string.stock_no_code, s.material))
    }
}

/** Two more ways to a colour: mix [rgb] with sliders, or photograph the filament and tap it. */
@Composable
private fun ColorTools(rgb: Int, onPick: (Int) -> Unit) {
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    var mixing by rememberSaveable { mutableStateOf(false) }
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    // Where the photo was sampled, as fractions of its width and height.
    var spot by remember { mutableStateOf(Offset(0.5f, 0.5f)) }
    val pick by rememberUpdatedState(onPick)
    fun sample(b: Bitmap, at: Offset) {
        spot = at
        pick(sampleColor(b.width, b.height, (at.x * b.width).toInt(), (at.y * b.height).toInt(), b::getPixel))
    }
    // The phone's camera app takes the picture and hands back a thumbnail: no camera permission, nothing stored.
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { shot ->
        // getPixel can't read a hardware bitmap.
        shot?.copy(Bitmap.Config.ARGB_8888, false)?.let { photo = it; sample(it, Offset(0.5f, 0.5f)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(mixing, { mixing = !mixing }, { Text(stringResource(R.string.spool_mix)) })
        FilterChip(photo != null, {
            if (photo != null) photo = null else try {
                camera.launch(null)
            } catch (_: ActivityNotFoundException) {
                snack.say(res.getString(R.string.no_app))
            }
        }, { Text(stringResource(R.string.spool_photo)) })
    }
    photo?.let { b ->
        Text(stringResource(R.string.spool_photo_tap), style = MaterialTheme.typography.bodyMedium)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Image(
                b.asImageBitmap(), stringResource(R.string.spool_photo_desc),
                Modifier.heightIn(max = 280.dp).aspectRatio(b.width.toFloat() / b.height)
                    .clip(MaterialTheme.shapes.medium)
                    .pointerInput(b) { detectTapGestures { sample(b, Offset(it.x / size.width, it.y / size.height)) } }
                    .drawWithContent {
                        drawContent()
                        val at = Offset(spot.x * size.width, spot.y * size.height)
                        val r = size.minDimension / 20
                        drawCircle(Color.Black, r + 2.dp.toPx(), at, style = Stroke(2.dp.toPx()))
                        drawCircle(Color.White, r, at, style = Stroke(2.dp.toPx()))
                    },
            )
        }
    }
    if (mixing) ColorSliders(rgb, onPick)
}

/** Hue, saturation and brightness of [rgb]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColorSliders(rgb: Int, onPick: (Int) -> Unit) {
    // Kept beside [rgb]: a grey has no hue and black no saturation, so reading them back would move the other sliders.
    var kept by remember { mutableStateOf(hsvOf(rgb)) }
    val hsv = if (rgbOf(kept) == rgb) kept else hsvOf(rgb)
    val (h, s, v) = hsv
    Column {
        listOf(
            Triple(R.string.spool_hue, 360f, (0..6).map { Color.hsv(it * 60f, 1f, 1f) }),
            Triple(R.string.spool_saturation, 1f, listOf(Color.hsv(h, 0f, v), Color.hsv(h, 1f, v))),
            Triple(R.string.spool_brightness, 1f, listOf(Color.Black, Color.hsv(h, s, 1f))),
        ).forEachIndexed { i, (label, max, track) ->
            val name = stringResource(label)
            Text(name, style = MaterialTheme.typography.labelLarge)
            val slider = remember { SliderState(hsv[i], 0, 0f..max) }
            slider.value = hsv[i]
            Slider(
                slider, { kept = hsv.toMutableList().apply { this[i] = it }; onPick(rgbOf(kept)) },
                Modifier.semantics { contentDescription = name },
                track = {
                    Box(
                        Modifier.fillMaxWidth().height(16.dp).clip(CircleShape).background(Brush.horizontalGradient(track))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                    )
                },
            )
        }
    }
}

private fun hsvOf(rgb: Int): List<Float> = FloatArray(3).also { android.graphics.Color.colorToHSV(rgb, it) }.toList()
private fun rgbOf(hsv: List<Float>) = android.graphics.Color.HSVToColor(hsv.toFloatArray()) and 0xFFFFFF

private val KRAFT = Color(0xFFD9A66C)
private val KRAFT_DARK = Color(0xFFB9824A)
private val INK = Color(0xFF3B2A1A)
private val HOLE = Color(0xFF6B4A2A)

/**
 * An Elegoo RFID spool seen flat, drawn in a 280-unit square around its centre: [tag]'s filament shows
 * in the window and past the rim, its name and temperatures are on the label, its weight on the gauge.
 */
@Composable
private fun Spool(tag: SpoolTag, state: TagWrite, modifier: Modifier) {
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary
    val pulse = if (state == TagWrite.Armed) {
        rememberInfiniteTransition(label = "armed").animateFloat(0f, 1f, infiniteRepeatable(tween(1600)), label = "wave").value
    } else 0f
    Canvas(modifier) {
        val filament = Color(0xFF000000 or tag.color.toLong())
        val winding = lerp(filament, Color.Black, 0.22f)
        // [size] is in drawing units: the canvas is scaled, so text is measured at that many pixels.
        fun DrawScope.text(
            s: String, x: Float, y: Float, size: Float, weight: FontWeight, color: Color = INK,
            centre: Boolean = true, middle: Boolean = false, maxWidth: Float = Float.MAX_VALUE,
        ) {
            fun measure(px: Float) = measurer.measure(s, TextStyle(color = color, fontSize = (px / density / fontScale).sp, fontWeight = weight))
            var t = measure(size)
            if (t.size.width > maxWidth) t = measure(size * maxWidth / t.size.width)
            val left = if (centre) x - t.size.width / 2f else x
            val top = if (middle) y - t.size.height / 2f else y - t.firstBaseline
            drawText(t, topLeft = Offset(left, top))
        }
        val unit = size.minDimension / 280f
        withTransform({ translate(center.x, center.y); scale(unit, unit, Offset.Zero) }) {
            // The filament wound out past the flange, then the flange.
            drawCircle(filament, 129f, Offset.Zero)
            for (r in 125..129 step 2) drawCircle(winding, r.toFloat(), Offset.Zero, style = Stroke(0.8f))
            if (pulse > 0f) drawCircle(accent.copy(alpha = 1f - pulse), 126f + 14f * pulse, Offset.Zero, style = Stroke(3f))
            drawCircle(KRAFT, 124f, Offset.Zero)
            drawCircle(KRAFT_DARK, 124f, Offset.Zero, style = Stroke(3f))
            drawCircle(HOLE, 31f, Offset.Zero)
            drawCircle(KRAFT_DARK, 31f, Offset.Zero, style = Stroke(3f))

            // One window on the left: the rim is its base, it points at the hole, the windings show through it.
            val window = Path().apply {
                moveTo(-52f, 0f)
                lineTo(-88.3f, -46.9f)
                arcTo(Rect(Offset.Zero, 100f), 208f, -56f, false)
                close()
            }
            drawPath(window, INK.copy(alpha = 0.35f), style = Stroke(13f, join = StrokeJoin.Round))
            drawPath(window, filament)
            drawPath(window, filament, style = Stroke(10f, join = StrokeJoin.Round))
            clipPath(window) { for (r in 40..104 step 3) drawCircle(winding, r.toFloat(), Offset.Zero, style = Stroke(1f)) }

            text("((·)) RFID", 0f, -103f, 8f, FontWeight.Bold)
            text("ELEGOO", 0f, -80f, 22f, FontWeight.ExtraBold)

            // Elegoo's remaining-filament gauge along the bottom, the tag's weight marked.
            listOf(1000, 750, 500, 250, 100).forEachIndexed { i, g ->
                val a = Math.toRadians(122.0 - i * 16)
                val c = cos(a).toFloat()
                val s = sin(a).toFloat()
                val on = g == tag.grams
                val inner = if (on) 98f else 104f
                drawLine(if (on) filament else INK, Offset(114f * c, 114f * s), Offset(inner * c, inner * s), if (on) 5f else 2f, StrokeCap.Round)
                text("${g}g", 90f * c, 90f * s + 3f, if (on) 11f else 8.5f, if (on) FontWeight.ExtraBold else FontWeight.SemiBold)
            }

            // The label: the filament's colour behind its name, then diameter and nozzle range.
            drawRoundRect(filament, Offset(38f, -14f), Size(76f, 26f), CornerRadius(3f))
            drawRoundRect(INK, Offset(38f, -14f), Size(76f, 26f), CornerRadius(3f), style = Stroke(1f))
            val onFilament = if (filament.luminance() > 0.4f) Color(0xFF1D1B20) else Color.White
            text(tag.name, 76f, -1f, 15f, FontWeight.ExtraBold, onFilament, middle = true, maxWidth = 70f)
            text("Ø 1.75 mm", 42f, 32f, 12f, FontWeight.Bold, centre = false)
            text("${tag.minTemp}–${tag.maxTemp} °C", 42f, 50f, 12f, FontWeight.Bold, centre = false, maxWidth = 72f)

            // Armed, written or failed, in a badge on the rim.
            if (state != TagWrite.Idle) translate(88f, -88f) {
                when (state) {
                    TagWrite.Armed -> {
                        drawCircle(accent, 20f, Offset.Zero)
                        for (r in listOf(8f, 14f)) {
                            drawArc(onAccent, -50f, 100f, false, Offset(-8f - r, -r), Size(2 * r, 2 * r), style = Stroke(3f, cap = StrokeCap.Round))
                        }
                    }
                    TagWrite.Written -> {
                        drawCircle(Color(0xFF1FA64A), 20f, Offset.Zero)
                        val tick = Path().apply { moveTo(-9f, 0f); lineTo(-3f, 7f); lineTo(9f, -7f) }
                        drawPath(tick, Color.White, style = Stroke(4f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    else -> {
                        drawCircle(Color(0xFFD32F2F), 20f, Offset.Zero)
                        drawLine(Color.White, Offset(-7f, -7f), Offset(7f, 7f), 4f, StrokeCap.Round)
                        drawLine(Color.White, Offset(7f, -7f), Offset(-7f, 7f), 4f, StrokeCap.Round)
                    }
                }
            }
        }
    }
}

/** [SpoolTagForm] in a bottom sheet, from a tray's details or from Settings. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpoolTagSheet(start: SpoolTag, onDismiss: () -> Unit) =
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        SpoolTagForm(start, PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp))
    }

/** A labelled row that opens a menu of [options]; [onPick] gets the chosen index. */
@Composable
private fun Picker(label: String, value: String, options: List<String>, modifier: Modifier, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        ListItem(
            overlineContent = { Text(label) },
            modifier = Modifier.clickable(role = Role.DropdownList) { open = true },
        ) { Text(value) }
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem({ Text(o) }, { open = false; onPick(i) }) }
        }
    }
}
