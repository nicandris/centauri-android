package app.centauri.remote

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.DateFormat
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.time.ZonedDateTime
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Wraps a printer command: a confirming buzz when it went out; if it couldn't be sent, a reject buzz and say so. */
@Composable
fun rememberCommand(): (Boolean) -> Unit {
    val snack = LocalSnackbar.current
    val haptic = LocalHapticFeedback.current
    val notSent = stringResource(R.string.not_sent)
    return remember(snack, haptic, notSent) {
        { sent ->
            haptic.performHapticFeedback(if (sent) HapticFeedbackType.Confirm else HapticFeedbackType.Reject)
            if (!sent) snack.say(notSent)
        }
    }
}

/** A spinner that TalkBack reads as [label]. */
@Composable
fun Spinner(
    modifier: Modifier = Modifier, label: String = stringResource(R.string.loading),
    strokeWidth: Dp = ProgressIndicatorDefaults.CircularStrokeWidth,
) = CircularProgressIndicator(modifier.semantics { contentDescription = label }, strokeWidth = strokeWidth)

@Composable
fun StatusScreen(
    c: PrinterLink, http: OkHttpClient, connected: Boolean, offline: Boolean, st: Status?, pad: PaddingValues,
    videoPaused: Boolean, onVideoPausedChange: (Boolean) -> Unit,
    onFullscreen: () -> Unit, onChooseFile: () -> Unit, onChangePrinter: () -> Unit, labs: Set<Lab>, wide: Boolean = false,
    stopAsked: Boolean = false, onStopAsked: () -> Unit = {},
) {
    // A Stop from the notification that can't be asked soon (no connection) is dropped, not kept for whatever prints next.
    LaunchedEffect(stopAsked) { if (stopAsked) { delay(STOP_ASK_WAIT_MS); onStopAsked() } }
    val column: @Composable (Modifier, @Composable () -> Unit) -> Unit = { m, content ->
        Column(m.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
    val cards: @Composable (Status) -> Unit = { s ->
        JobCard(c, http, s, connected, onChooseFile, labs, stopAsked, onStopAsked)
        TempsCard(c, s, connected)
        CanvasCard(c, labs)
    }
    val camera: @Composable () -> Unit = { CameraView(c, http, false, videoPaused, onVideoPausedChange, onFullscreen) }
    // Rotating or folding flips [wide] and puts the camera and the cards elsewhere in the layout. As movable
    // content they take their state along (an open Stop dialog, the video stream, zoom) instead of being rebuilt.
    val currentCamera by rememberUpdatedState(camera)
    val currentCards by rememberUpdatedState(cards)
    val movingCamera = remember { movableContentOf { currentCamera() } }
    val movingCards = remember { movableContentOf<Status> { currentCards(it) } }
    val base = Modifier.fillMaxSize().padding(pad)
    when {
        offline -> column(base) { Offline(c, onChangePrinter) }
        // Only before the first status: a short reconnect (the top bar says so) keeps the last one on screen, its actions held.
        st == null -> column(base) { Connecting(c) }
        // Wide windows: the camera on the left, everything else beside it.
        wide -> Row(base) {
            column(Modifier.weight(1f)) { movingCamera() }
            column(Modifier.weight(1f)) { ClockWarning(c); movingCards(st) }
        }
        else -> column(base) {
            ClockWarning(c)
            movingCamera()
            movingCards(st)
        }
    }
}

/** How long a Stop tapped in the notification waits for a job it can be asked about. */
private const val STOP_ASK_WAIT_MS = 10_000L

/** The first seconds of a connection: which printer it's trying, so the wait has context. */
@Composable
private fun Connecting(c: PrinterLink) {
    val name by c.name.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spinner()
        Text(
            stringResource(R.string.connecting_to, c.displayName(LocalResources.current, name), c.printer.ip),
            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A one-line note while the printer's clock is stuck at 1970 (it couldn't reach a time server), with the details on request. */
@Composable
private fun ClockWarning(c: PrinterLink) {
    val on by Hub.clockWarning.collectAsStateWithLifecycle()
    val clock by c.clock.collectAsStateWithLifecycle()
    var more by rememberSaveable { mutableStateOf(false) }
    if (!on || clock?.let(::clockUnset) != true) return
    val snack = LocalSnackbar.current
    val hidden = stringResource(R.string.clock_hidden)
    // A warning, not an error: Primer's attention yellow.
    val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onTertiaryContainer)
    Card(
        Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp)) {
            Text(
                stringResource(if (more) R.string.clock_warning else R.string.clock_warning_short), Modifier.padding(end = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(Modifier.align(Alignment.End)) {
                if (!more) TextButton(onClick = { more = true }, colors = colors) { Text(stringResource(R.string.learn_more)) }
                TextButton(onClick = { Hub.setClockWarning(false); snack.say(hidden) }, colors = colors) {
                    Text(stringResource(R.string.hide))
                }
            }
        }
    }
}

/** Unreachable: retry, look for the printer at a new address (DHCP), or pick another. */
@Composable
private fun Offline(c: PrinterLink, onChangePrinter: () -> Unit) {
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val searching by Hub.searching.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.offline_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(R.string.offline_body, c.printer.ip),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(onClick = c::reconnect) { Text(stringResource(R.string.retry)) }
        if (Feature.FIND in c.features) OutlinedButton(
            onClick = {
                val was = c.printer.ip
                scope.launch {
                    // Asked for by tapping: a new address is used straight away.
                    val p = Hub.relocate()?.also { if (it.ip != was) Hub.moveTo(it) }
                    snack.say(
                        when {
                            p == null -> res.getString(R.string.find_none)
                            p.ip != was -> res.getString(R.string.find_moved, p.ip)
                            else -> res.getString(R.string.find_same)
                        },
                    )
                }
            },
            enabled = !searching,
        ) {
            if (searching) Spinner(Modifier.size(18.dp), stringResource(R.string.find_searching), 2.dp)
            else Text(stringResource(R.string.find_again))
        }
        TextButton(onClick = onChangePrinter) { Text(stringResource(R.string.menu_change_printer)) }
    }
}

/**
 * Live camera with tap-for-controls, light toggle, fullscreen, pinch or double-tap zoom and "Save
 * frame". [paused] is hoisted so it survives entering and leaving fullscreen.
 */
@Composable
fun CameraView(
    c: PrinterLink, http: OkHttpClient, fullscreen: Boolean,
    paused: Boolean, onPausedChange: (Boolean) -> Unit, onToggleFullscreen: () -> Unit,
) {
    val command = rememberCommand()
    val ctx = LocalContext.current
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    var showControls by remember { mutableStateOf(false) }
    // Holds a video slot only while visible and playing; pausing freezes the last frame.
    LifecycleResumeEffect(c, paused) {
        // Capture now: by the time cleanup runs, `paused` already holds the new value.
        val playing = !paused
        if (playing) c.video(true)
        onPauseOrDispose { if (playing) c.video(false) }
    }
    // Bumped by a tap on a control, so the controls stay while they are being used.
    var touched by remember { mutableIntStateOf(0) }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(showControls, paused, touched) {
        if (showControls && !paused) {
            // As long as TalkBack and switch users need to reach a control (the system's own setting).
            delay(accessibility?.calculateRecommendedTimeoutMillis(2500L, containsIcons = true, containsControls = true) ?: 2500L)
            showControls = false
        }
    }
    val connected by c.connected.collectAsStateWithLifecycle()
    val url by c.videoUrl.collectAsStateWithLifecycle()
    val problem by c.videoProblem.collectAsStateWithLifecycle()
    // Only the light matters here; don't recompose the camera for every status push.
    val light by remember(c) { c.status.map { it?.light }.distinctUntilChanged() }.collectAsStateWithLifecycle(null)
    val controlsLabel = stringResource(R.string.camera_controls)
    // The newest frame, for "Save frame"; not state, so frames don't recompose the controls.
    val latest = remember { AtomicReference<Bitmap?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    fun zoomTo(s: Float, by: Offset) {
        scale = s.coerceIn(1f, 4f)
        pan = Offset(clampPan(by.x, scale, box.width.toFloat()), clampPan(by.y, scale, box.height.toFloat()))
    }
    val zoom = rememberTransformableState { _, change, move, _ -> zoomTo(scale * change, pan + move) }
    val surface: @Composable (Modifier) -> Unit = { m ->
        Box(
            m.onSizeChanged { box = it }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { showControls = !showControls },
                        onDoubleTap = { zoomTo(if (scale > 1f) 1f else 2f, Offset.Zero) },
                    )
                }
                .transformable(zoom, canPan = { scale > 1f })
                .semantics { onClick(controlsLabel) { showControls = !showControls; true } },
            Alignment.Center,
        ) {
            // Only the picture zooms and pans; what is said over it stays put.
            val picture = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = pan.x; translationY = pan.y }
            val still = c.stillFrame
            if (still != null) Image(painterResource(still), stringResource(R.string.camera), picture, contentScale = ContentScale.Fit)
            else CameraFrame(http, url, paused, connected, problem, picture, latest::set)
            val controls = showControls || paused
            if (c.stillFrame == null && controls) {
                FilledTonalIconButton(onClick = { onPausedChange(!paused) }, modifier = Modifier.size(64.dp)) {
                    Icon(
                        painterResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause),
                        stringResource(if (paused) R.string.camera_play else R.string.camera_pause), Modifier.size(36.dp),
                    )
                }
            }
            light?.let { on ->
                FilledIconToggleButton(
                    checked = on, onCheckedChange = { touched++; command(c.setLight(it)) },
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                ) { Icon(painterResource(R.drawable.ic_lightbulb), stringResource(R.string.chamber_light)) }
            }
            if (controls) {
                FilledTonalIconButton(
                    onClick = {
                        touched++
                        val frame = latest.get() ?: c.stillFrame?.let { BitmapFactory.decodeResource(res, it) }
                        // Process-wide: leaving the camera mid-save must not leave a half-written picture.
                        Hub.scope.launch {
                            val ok = frame != null && saveFrame(ctx, frame, "centauri-${System.currentTimeMillis()}")
                            snack.say(res.getString(if (ok) R.string.frame_saved else R.string.frame_not_saved))
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
                ) { Icon(painterResource(R.drawable.ic_download), stringResource(R.string.save_frame)) }
            }
            // Not while reconnecting: the last status would pass for the current one.
            if (fullscreen && controls && connected) FullscreenStrip(c, Modifier.align(Alignment.BottomCenter).padding(horizontal = 72.dp, vertical = 14.dp))
            FilledTonalIconButton(onClick = onToggleFullscreen, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                Icon(
                    painterResource(if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen),
                    stringResource(if (fullscreen) R.string.exit_fullscreen else R.string.fullscreen),
                )
            }
        }
    }
    if (fullscreen) surface(Modifier.fillMaxSize().background(Color.Black))
    else Card(Modifier.fillMaxWidth(), border = cardBorder(), shape = MaterialTheme.shapes.large) {
        surface(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black))
    }
}

/** Fullscreen: the job's name, progress and finish over the picture, shown and hidden with the controls. */
@Composable
private fun FullscreenStrip(c: PrinterLink, modifier: Modifier) {
    val ctx = LocalContext.current
    val st by c.status.collectAsStateWithLifecycle()
    val p = st?.print?.takeIf { showsJob(it.file, it.status) } ?: return
    val parts = listOfNotNull(
        jobName(p.file).title.ifEmpty { null }, stringResource(R.string.progress_percent, p.progress),
        if (p.status == PrintState.PRINTING) remainingS(p)?.let { finishText(ctx, it) } else printStatusLabel(LocalResources.current, p.status),
    )
    Text(
        parts.joinToString(" · "),
        modifier.background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.small).padding(horizontal = 12.dp, vertical = 6.dp),
        color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** [finishWhen] for a job with [leftS] seconds to go (see [remainingS]), in the phone's 12/24 h format. */
private fun finishText(ctx: Context, leftS: Int) =
    finishWhen(ctx.resources, ZonedDateTime.now(), leftS) { DateFormat.getTimeFormat(ctx).format(Date.from(it.toInstant())) }

/**
 * The live picture. Its own composable so a new frame (several per second) only recomposes
 * this. Pausing stops reading frames at once; the printer's video is released a moment later.
 */
@Composable
@Suppress("ModifierParameter") // [picture] is for the frame only, not the note over it
private fun BoxScope.CameraFrame(
    http: OkHttpClient, url: String?, paused: Boolean, connected: Boolean, problem: Int?, picture: Modifier, onFrame: (Bitmap) -> Unit,
) {
    // Streams that keep failing (an HTTP error, nothing listening) say so rather than spin forever.
    var failures by remember(url) { mutableIntStateOf(0) }
    // The frame on screen is kept through a dropped stream; this marks it as no longer live.
    var stale by remember(url) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val frame by produceState<Bitmap?>(null, url, paused, lifecycle) {
        val u = url ?: return@produceState
        if (paused) return@produceState // keep showing the last frame
        // Effects outlive a stopped activity: without this the stream (and its retries) would run in the background.
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // The stream drops whenever the printer toggles video; keep reconnecting while visible.
            var wait = 1_000L
            try {
                while (true) {
                    try {
                        mjpegFrames(http, u).collect { value = it; onFrame(it); Hub.liveFrame = it; wait = 1_000L; failures = 0; stale = false }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // dropped stream or unusable URL from the printer: back off and retry
                        failures++
                        stale = true
                    }
                    Hub.liveFrame = null
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(10_000L)
                }
            } finally {
                Hub.liveFrame = null // paused, hidden or gone: the monitor opens its own stream again
            }
        }
    }
    val f = frame
    if (f != null) Image(f.asImageBitmap(), stringResource(R.string.camera), picture, contentScale = ContentScale.Fit)
    // The last frame stays up when the stream stops (produceState keeps it): say so over it, or it passes for live.
    val note = cameraNote(connected, paused, problem, failing = if (f == null) failures >= 2 else stale)
    if (note != null) Text(
        stringResource(note),
        if (f == null) Modifier.padding(16.dp)
        else Modifier.align(Alignment.TopCenter).padding(horizontal = 64.dp, vertical = 8.dp)
            .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.small).padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        color = Color.White, textAlign = TextAlign.Center,
    )
    // Waiting for the first frame, or (over a kept one) for the printer to hand out the stream again.
    else if (!paused && (f == null || url == null)) Spinner()
}

/**
 * Hidden system bars (swipe to peek) while composed, and landscape on phones: Android 16+ ignores the orientation
 * request on large screens (sw ≥ 600 dp), which stay in whatever way the user holds them. Restores both on exit.
 */
@Composable
fun ImmersiveLandscape() {
    val activity = LocalActivity.current ?: return
    DisposableEffect(activity) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun JobCard(
    c: PrinterLink, http: OkHttpClient, st: Status, live: Boolean, onChooseFile: () -> Unit, labs: Set<Lab>,
    stopAsked: Boolean, onStopAsked: () -> Unit,
) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val command = rememberCommand()
    val p = st.print
    val s = p.status
    val name = jobName(p.file)
    val thumb by c.thumbnail.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var reprint by rememberSaveable { mutableStateOf<String?>(null) }
    var speedOpen by remember { mutableStateOf(false) }
    // A sent Pause, Resume or Stop shows nothing until the printer reports the new state: the buttons wait
    // for that (or a few seconds), so a second tap doesn't send it again.
    var pending by remember(s) { mutableStateOf(false) }
    LaunchedEffect(pending) { if (pending) { delay(5000); pending = false } }
    val send: (Boolean) -> Unit = { sent -> command(sent); if (sent) pending = true }
    val askStop = { confirm = Confirm(R.string.stop_title, stopBody(name.title), name.title, R.string.stop_confirm, true) { confirmedStop(ctx, c) } }
    // The notification's Stop opened the app: ask here, if the job can still be stopped. While reconnecting
    // the status is the last one known, so it waits (and StatusScreen drops it if that takes long).
    LaunchedEffect(stopAsked, live) {
        if (!stopAsked || !live) return@LaunchedEffect
        if (canStop(st)) askStop()
        onStopAsked()
    }
    // Why it stopped (runout, jam, came loose…) is only in the job's history details.
    val reason by produceState<Int?>(null, p.taskId, s) {
        value = null
        if (!(printStatusIsError(s) || s == PrintState.PAUSED) || p.taskId.isEmpty() || Feature.ERROR_REASON !in c.features) return@produceState
        // One lost answer mustn't leave "Printer error" up for as long as the state lasts: ask again, a little slower each time.
        var wait = 2_000L
        while (true) {
            try {
                value = c.taskDetails(p.taskId)?.errorReason?.takeIf { it != 0 }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(wait)
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }
    val pauseReason by c.pauseReason.collectAsStateWithLifecycle()
    // Seconds to go; null while the printer has no estimate yet or has run past it.
    val left = remainingS(p)
    // Announced when the state changes (Printing → Paused → Complete), not on every percent.
    val polite = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val progress: @Composable () -> Unit = {
        val progressLabel = stringResource(R.string.print_progress)
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(
                progress = { p.progress / 100f }, drawStopIndicator = {},
                modifier = Modifier.weight(1f).semantics { contentDescription = progressLabel },
            )
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.progress_percent, p.progress), style = MaterialTheme.typography.titleMedium)
        }
    }
    Card(Modifier.fillMaxWidth(), border = cardBorder(), shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!showsJob(p.file, s)) {
                Text(
                    if (st.machine == 0) stringResource(R.string.ready_to_print) else machineStatusLabel(res, st.machine),
                    polite, style = MaterialTheme.typography.headlineSmall,
                )
                // The machine can be busy (starting a print, levelling…) before the job shows up.
                if (st.machine !in MACHINE_STARTING_JOB) FilledTonalButton(onClick = onChooseFile) { Text(stringResource(R.string.choose_file)) }
                if (st.machine == 0) RecentPrints(c) { reprint = it }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val thumbModifier = Modifier.size(72.dp).clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                val bundled = c.jobThumbnailRes
                val downloaded = thumb
                if (downloaded != null) Image(downloaded.asImageBitmap(), null, thumbModifier)
                else if (bundled != null) Image(painterResource(bundled), null, thumbModifier, contentScale = ContentScale.Fit)
                if (downloaded != null || bundled != null) Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        printStatusLabel(res, s), polite, style = MaterialTheme.typography.labelLarge,
                        color = if (printStatusIsError(s)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    // An error can blank the file name; the state above is all there is then.
                    if (name.title.isNotEmpty()) Text(name.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    name.detail(res)?.let {
                        Text(
                            it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            when {
                s == PrintState.COMPLETE -> {
                    Text(stringResource(R.string.took, formatDuration(res, p.elapsedS)), style = MaterialTheme.typography.bodyLarge)
                    FinalFrame(p.taskId)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { reprint = c.jobPath(p.file) }) { Text(stringResource(R.string.history_print_again)) }
                        OutlinedButton(onClick = onChooseFile) { Text(stringResource(R.string.print_another)) }
                    }
                }
                s == PrintState.STOPPED -> {
                    Text(stringResource(R.string.stopped_at_layer, p.layer, p.totalLayers), style = MaterialTheme.typography.bodyLarge)
                    FilledTonalButton(onClick = onChooseFile) { Text(stringResource(R.string.choose_file)) }
                }
                printStatusIsError(s) -> ErrorHero(reason, live && !pending, askStop)
                // No finish time while paused: it would only creep forward with the clock.
                s == PrintState.PAUSED -> {
                    Text(
                        if (left == null) stringResource(R.string.paused_at_layer, p.layer, p.totalLayers)
                        else stringResource(R.string.paused_at, p.layer, p.totalLayers, formatDuration(res, left)),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    (reason?.let { errorReasonLabel(res, it) } ?: pauseReason?.text(res))?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
                    }
                    progress()
                    JobButtons(c, s, name.title, live, pending, send) { confirm = it }
                    SkipObjects(c, live)
                }
                else -> {
                    printStep(s)?.let { StartSteps(it) }
                    // No "Finishes in 1m" while there is no estimate yet (checking, heating) or it has been overrun.
                    if (left != null) Text(finishText(ctx, left), style = MaterialTheme.typography.headlineMedium)
                    progress()
                    Text(
                        if (left == null) stringResource(R.string.layer_of, p.layer, p.totalLayers)
                        else stringResource(R.string.layer_left, p.layer, p.totalLayers, formatDuration(res, left)),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // The speed as the Control tab shows it, and a shortcut to change it.
                    val changeSpeed = stringResource(R.string.speed_change)
                    AssistChip(
                        onClick = { speedOpen = true }, label = { Text(speedLabel(res, p.speedPct)) }, enabled = live,
                        modifier = Modifier.semantics { onClick(changeSpeed) { speedOpen = true; true } },
                    )
                    if (s == PrintState.PRINTING && left != null && left >= RELATIVE_ETA_S) FinishActions(name.title, left)
                    JobButtons(c, s, name.title, live, pending, send) { confirm = it }
                    SkipObjects(c, live)
                    // The printer's own screen offers these during the matching step only.
                    if (Lab.PRINT_STEPS in labs) when (s) {
                        PrintState.PREHEATING -> if (Feature.SKIP_PREHEAT in c.features) OutlinedButton(onClick = { command(c.skipPreheat()) }, enabled = live) {
                            Text(stringResource(R.string.skip_preheat))
                            LabsBadge()
                        }
                        PrintState.AUTO_FEEDING -> if (Feature.STOP_FEED in c.features) OutlinedButton(onClick = { command(c.stopFeed()) }, enabled = live) {
                            Text(stringResource(R.string.stop_feed))
                            LabsBadge()
                        }
                    }
                }
            }
        }
    }
    confirm?.let { cf ->
        ConfirmDialog(
            title = stringResource(cf.title), body = stringResource(cf.body, cf.job), confirm = stringResource(cf.confirmLabel),
            onConfirm = { send(cf.action()) }, destructive = cf.destructive,
        ) { confirm = null }
    }
    reprint?.let { ReprintDialog(c, http, it, st.takeIf { live }) { reprint = null } }
    if (speedOpen) SpeedTargetDialog(c, st) { speedOpen = false }
}

/** Opens the job's objects, to give up on one that came loose and finish the rest. Hidden when there is no choice to make. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkipObjects(c: PrinterLink, live: Boolean) {
    val objects by c.objects.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf<String?>(null) }
    if (!canSkipObjects(objects)) return
    val command = rememberCommand()
    TextButton(onClick = { open = true }, enabled = live) { Text(stringResource(R.string.skip_object)) }
    if (open) ModalBottomSheet(onDismissRequest = { open = false }) {
        ObjectList(objects, Modifier.verticalScroll(rememberScrollState())) { asked = it }
    }
    asked?.let { name ->
        ConfirmDialog(
            title = stringResource(R.string.skip_object_title, objects.indexOfFirst { it.name == name } + 1, objectTitle(name)),
            body = stringResource(R.string.skip_object_body), confirm = stringResource(R.string.skip_object_confirm),
            onConfirm = { command(c.skipObject(name)); open = false }, destructive = true,
        ) { asked = null }
    }
}

/** The plate seen from above with the objects numbered, and the same numbers as a list to pick from. */
@Composable
internal fun ObjectList(objects: List<PrintObject>, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.skip_object), style = MaterialTheme.typography.headlineSmall)
        if (objects.any { it.outline.isNotEmpty() }) PlateMap(objects)
        objects.forEachIndexed { i, o ->
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !o.skipped, role = Role.Button) { onPick(o.name) }.heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val faded = if (o.skipped) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                Text("${i + 1}", Modifier.width(32.dp), style = MaterialTheme.typography.titleMedium, color = faded)
                Text(objectTitle(o.name), Modifier.weight(1f), color = faded, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val state = if (o.skipped) R.string.object_skipped else if (o.printing) R.string.object_printing else null
                state?.let { Text(stringResource(it), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

/** The Centauri Carbon's plate, mm. */
private const val PLATE_MM = 256f

/** The objects' outlines on the plate, its front edge at the bottom. The list below says the same to TalkBack. */
@Composable
private fun PlateMap(objects: List<PrintObject>) {
    val measurer = rememberTextMeasurer()
    val number = MaterialTheme.typography.titleMedium
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.medium).background(colors.surfaceVariant).drawBehind {
            fun at(p: Pair<Float, Float>) = Offset(p.first / PLATE_MM * size.width, (1 - p.second / PLATE_MM) * size.height)
            objects.forEachIndexed { i, o ->
                if (o.outline.isEmpty()) return@forEachIndexed
                val points = o.outline.map(::at)
                val path = Path().apply { points.forEachIndexed { n, p -> if (n == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }; close() }
                val (fill, ink) = when {
                    o.skipped -> Color.Transparent to colors.onSurfaceVariant
                    o.printing -> colors.primary to colors.onPrimary
                    else -> colors.secondaryContainer to colors.onSecondaryContainer
                }
                drawPath(path, fill)
                drawPath(path, colors.outline, style = Stroke(1.dp.toPx()))
                val box = path.getBounds()
                val text = measurer.measure("${i + 1}", number)
                drawText(text, ink, box.center - Offset(text.size.width / 2f, text.size.height / 2f))
            }
        },
    )
}

/** Large text (about 130 % and up): rows of side-by-side items wrap or stack instead of clipping. */
@Composable
private fun largeText() = LocalDensity.current.fontScale >= 1.3f

/** Marks an untested feature switched on in Labs. */
@Composable
private fun LabsBadge() {
    Spacer(Modifier.width(8.dp))
    Badge(
        containerColor = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) { Text(stringResource(R.string.menu_labs)) }
}

/** The printer stopped on an error: why, what to do about it, and Stop. */
@Composable
private fun ErrorHero(reason: Int?, canStop: Boolean, onStop: () -> Unit) {
    val res = LocalResources.current
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                reason?.let { errorReasonLabel(res, it) } ?: stringResource(R.string.alert_error),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(stringResource(whatToDo(reason)), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = onStop, enabled = canStop, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.stop)) }
        }
    }
}

/** Heat → Level → Print while a job starts, the current step highlighted. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StartSteps(step: Int) {
    val labels = listOf(R.string.step_heat, R.string.step_level, R.string.step_print).map { stringResource(it) }
    val desc = stringResource(R.string.step_of, step + 1, labels.size, labels[step])
    FlowRow(
        Modifier.semantics(mergeDescendants = true) { contentDescription = desc },
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        labels.forEachIndexed { i, label ->
            val reached = i <= step
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(24.dp).clip(CircleShape)
                        .background(if (reached) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant),
                    Alignment.Center,
                ) {
                    Text(
                        "${i + 1}", style = MaterialTheme.typography.labelMedium,
                        color = if (reached) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    label, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelLarge,
                    color = if (i == step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** For long prints: put the finish in the calendar or set an alarm for it, through the phone's own apps. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FinishActions(job: String, remainingS: Int) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    val open = { make: (String, ZonedDateTime) -> Intent ->
        try {
            ctx.startActivity(make(res.getString(R.string.calendar_title, job), ZonedDateTime.now().plusSeconds(remainingS.toLong())))
        } catch (_: ActivityNotFoundException) {
            snack.say(res.getString(R.string.no_app))
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(
            onClick = { open { title, end -> calendarIntent(title, end.toInstant().toEpochMilli()) } },
            label = { Text(stringResource(R.string.add_calendar)) },
        )
        if (alarmFits(remainingS)) AssistChip(onClick = { open(::alarmIntent) }, label = { Text(stringResource(R.string.set_alarm)) })
    }
}

/** Idle: how the last print ended, and the last few jobs as one-tap reprints. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentPrints(c: PrinterLink, onReprint: (String) -> Unit) {
    val res = LocalResources.current
    val history by produceState<List<HistoryEntry>?>(null, c) { value = orNull { c.history(cached = true) } }
    val list = history?.takeIf { it.isNotEmpty() } ?: return
    Text(lastOutcome(res, list.first()), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(stringResource(R.string.history_print_again), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        recentJobs(list).forEach { e ->
            val title = jobName(e.path).title
            val desc = stringResource(R.string.reprint_desc, title)
            AssistChip(
                onClick = { onReprint(e.path) }, modifier = Modifier.semantics { contentDescription = desc },
                label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

/** The camera frame the monitor took as [taskId] finished, if it took one. */
@Composable
private fun FinalFrame(taskId: String) {
    val frame by Hub.finishFrame.collectAsStateWithLifecycle()
    val f = finishFrameFor(frame, taskId) ?: return
    Image(
        f.asImageBitmap(), stringResource(R.string.final_frame),
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(MaterialTheme.shapes.medium).background(Color.Black),
        contentScale = ContentScale.Fit,
    )
}

@Composable
private fun JobButtons(
    c: PrinterLink, s: Int, job: String, live: Boolean, pending: Boolean, command: (Boolean) -> Unit, ask: (Confirm) -> Unit,
) {
    // Mid-transition, or a command of ours is on its way: the buttons wait.
    val busy = printStatusIsTransition(s) || pending
    val buttons: @Composable (Modifier) -> Unit = { m -> JobButtonPair(c, s, job, live, busy, command, ask, m) }
    if (largeText()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons(Modifier.fillMaxWidth()) }
    else Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) { buttons(Modifier.weight(1f)) }
}

@Composable
private fun JobButtonPair(
    c: PrinterLink, s: Int, job: String, live: Boolean, busy: Boolean, command: (Boolean) -> Unit, ask: (Confirm) -> Unit, modifier: Modifier,
) {
    FilledTonalButton(
        onClick = {
            if (s == PrintState.PAUSED) command(c.resume())
            else ask(Confirm(R.string.pause_title, R.string.pause_body, job, R.string.pause, false, c::pause))
        },
        enabled = live && !busy && (s == PrintState.PAUSED || s == PrintState.PRINTING),
        modifier = modifier,
        // Paused: Resume is the thing to do, so it gets the strongest colour.
        colors = if (s == PrintState.PAUSED) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
    ) {
        if (busy) Spinner(Modifier.size(18.dp), printStatusLabel(LocalResources.current, s), 2.dp)
        else Text(stringResource(if (s == PrintState.PAUSED) R.string.resume else R.string.pause))
    }
    val ctx = LocalContext.current
    OutlinedButton(
        onClick = { ask(Confirm(R.string.stop_title, stopBody(job), job, R.string.stop_confirm, true) { confirmedStop(ctx, c) }) },
        enabled = live && !busy,
        modifier = modifier,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text(stringResource(R.string.stop)) }
}

private class Confirm(
    val title: Int, val body: Int, val job: String, val confirmLabel: Int, val destructive: Boolean, val action: () -> Boolean,
)

/** Nozzle, bed and chamber; tapping the nozzle or bed sets its target. With large text they wrap onto more lines. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TempsCard(c: PrinterLink, st: Status, live: Boolean) {
    var editing by remember { mutableStateOf<Boolean?>(null) } // true: nozzle, false: bed
    val temps: @Composable (Modifier) -> Unit = { m ->
        // No setting a target while reconnecting: it couldn't be sent.
        Temp(stringResource(R.string.nozzle), st.nozzle, st.nozzleTarget, m, onClick = ({ editing = true }).takeIf { live })
        Temp(stringResource(R.string.bed), st.bed, st.bedTarget, m, onClick = ({ editing = false }).takeIf { live })
        Temp(stringResource(R.string.chamber), st.chamber, null, m, onClick = null)
    }
    Card(Modifier.fillMaxWidth(), border = cardBorder()) {
        if (largeText()) FlowRow(Modifier.padding(8.dp)) { temps(Modifier.widthIn(min = 140.dp)) }
        else Row(Modifier.padding(8.dp)) { temps(Modifier.weight(1f)) }
    }
    editing?.let { nozzle -> TargetTempDialog(c, st, nozzle) { editing = null } }
}

/** The Canvas's trays, the one feeding the nozzle outlined; tap one for its details. Only shown while a Canvas is attached. */
@Composable
private fun CanvasCard(c: PrinterLink, labs: Set<Lab>) {
    val canvas by c.canvas.collectAsStateWithLifecycle()
    var details by remember { mutableStateOf<Tray?>(null) }
    var tagFor by remember { mutableStateOf<SpoolTag?>(null) }
    // No card for a Canvas that reports no connected trays.
    val cv = canvas?.takeIf { it.trays.isNotEmpty() } ?: return
    val detailsLabel = stringResource(R.string.tray_details)
    Card(Modifier.fillMaxWidth(), border = cardBorder()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.canvas), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // Four to a row (one Canvas unit): eight side by side would be under 48 dp wide on a phone.
            cv.trays.chunked(4).forEach { unit ->
                Row {
                    unit.forEach { t ->
                        val desc = trayDescription(t, cv.isActive(t))
                        Column(
                            Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.medium)
                                .clickable(onClickLabel = detailsLabel, role = Role.Button) { details = t }
                                .semantics(mergeDescendants = true) { contentDescription = desc }.padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TraySwatch(t, cv.isActive(t), 36)
                            Text(t.label, style = MaterialTheme.typography.labelLarge)
                            Text(
                                if (t.loaded) t.type.ifEmpty { "–" } else stringResource(R.string.tray_empty),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
    details?.let { t ->
        val writeTag = if (t.loaded) ({ details = null; tagFor = SpoolTag.forTray(t) }) else null
        TraySheet(t, cv.isActive(t), writeTag) { details = null }
    }
    tagFor?.let { SpoolTagSheet(it) { tagFor = null } }
}

/** What the printer knows about one tray, and (Labs) a button to write it to a spool tag. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TraySheet(t: Tray, active: Boolean, onWriteTag: (() -> Unit)?, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TraySwatch(t, active, 48)
                Text(
                    listOfNotNull(t.label, if (active) stringResource(R.string.tray_in_use) else null).joinToString(" · "),
                    Modifier.padding(start = 16.dp), style = MaterialTheme.typography.titleLarge,
                )
            }
            val facts = if (!t.loaded) listOf(R.string.tray_status to stringResource(R.string.tray_empty))
            else listOf(
                R.string.tray_brand to t.brand, R.string.tray_filament to t.name, R.string.tray_type to t.type,
                R.string.tray_colour to (t.color?.let { "#%06X".format(it) } ?: ""),
            ).filter { it.second.isNotEmpty() }
            facts.forEach { (label, value) ->
                Row(Modifier.semantics(mergeDescendants = true) {}) {
                    Text(
                        stringResource(label), Modifier.weight(2f), style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(value, Modifier.weight(3f), style = MaterialTheme.typography.bodyLarge)
                }
            }
            onWriteTag?.let { OutlinedButton(it) { Text(stringResource(R.string.spool_tag_write)) } }
        }
    }
}

/** A tray's colour as a circle; empty trays are a hollow ring, the one in use gets a thick outline. */
@Composable
fun TraySwatch(t: Tray, active: Boolean, sizeDp: Int) = Swatch(t.color?.takeIf { t.loaded }, sizeDp, active)

/** A filament's [color] (0xRRGGBB) as a circle; a hollow ring when it isn't known. */
@Composable
internal fun Swatch(color: Int?, sizeDp: Int, active: Boolean = false) {
    val ring = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Box(
        Modifier.size(sizeDp.dp).clip(CircleShape)
            .background(color?.let { Color(0xFF000000 or it.toLong()) } ?: Color.Transparent)
            .border(if (active) 3.dp else 1.dp, ring, CircleShape),
    )
}

/** What TalkBack reads for a tray: "A1, ELEGOO PLA+, in use" or "A4, empty". */
@Composable
fun trayDescription(t: Tray, active: Boolean): String {
    val what = if (!t.loaded) stringResource(R.string.tray_empty)
        else listOf(t.brand, t.name.ifEmpty { t.type }).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "–" }
    return listOfNotNull(t.label, what, if (active) stringResource(R.string.tray_in_use) else null).joinToString(", ")
}

/** GitHub-style 1 dp outline around the status cards. */
@Composable
private fun cardBorder() = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

/**
 * "250 °C" at target; the target appears only while heating or cooling toward it. TalkBack reads it
 * in one go ("Nozzle 220 degrees, heading to 250"); [onClick] makes it a button that sets the target.
 */
@Composable
private fun Temp(label: String, actual: Double, target: Double?, modifier: Modifier, onClick: (() -> Unit)?) {
    val spoken = when {
        target == 0.0 -> stringResource(R.string.temp_spoken_off, label, actual)
        target != null && abs(actual - target) >= 3 -> stringResource(R.string.temp_spoken_to, label, actual, target)
        else -> stringResource(R.string.temp_spoken, label, actual)
    }
    val changeLabel = stringResource(R.string.change_target)
    val tap = onClick?.let { Modifier.clip(MaterialTheme.shapes.medium).clickable(onClickLabel = changeLabel, role = Role.Button, onClick = it) }
    Column(modifier.then(tap ?: Modifier).semantics(mergeDescendants = true) { contentDescription = spoken }.padding(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.temp_c, actual), style = MaterialTheme.typography.titleLarge)
        when {
            target == null -> {}
            target == 0.0 -> Text(
                stringResource(R.string.off), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            abs(actual - target) >= 3 -> Text(
                stringResource(R.string.temp_to, target), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}
