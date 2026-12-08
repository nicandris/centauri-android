package app.centauri.remote

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.launch

/** Open-source libraries the app ships, with their licences. */
private val LIBRARIES = listOf(
    "AndroidX, Jetpack Compose, Material 3" to "Apache License 2.0",
    "Kotlin, kotlinx.coroutines" to "Apache License 2.0",
    "OkHttp, Okio" to "Apache License 2.0",
)

/** What the app is, its version, licence and the libraries it uses. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(firmware: String, onBack: () -> Unit) {
    var whatsNew by remember { mutableStateOf(false) }
    if (whatsNew) return WhatsNewScreen(onBack = { whatsNew = false })
    BackHandler(onBack = onBack)
    val version = appVersion()
    val open = rememberOpenLink()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_about)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(LocalSnackbar.current) },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).readableWidth().verticalScroll(rememberScrollState())) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // The launcher icon, drawn from its layers (Compose can't paint an adaptive icon).
                Box(Modifier.size(96.dp).background(colorResource(R.color.ic_launcher_background), RoundedCornerShape(22.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize())
                }
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
                Text(
                    stringResource(R.string.about_version, version),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(stringResource(R.string.about_body), Modifier.padding(top = 8.dp), textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.about_trademarks), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinkRow(R.string.about_source, stringResource(R.string.about_source_body)) { open(REPO_URL) }
            LinkRow(R.string.about_report, stringResource(R.string.about_report_body)) { open(issueUrl("", firmware, version)) }
            LinkRow(R.string.about_whats_new, stringResource(R.string.about_whats_new_body)) { whatsNew = true }
            if (BuildConfig.UPDATE_CHECK) UpdateRow(version, open)
            ListItem(
                supportingContent = { Text(stringResource(R.string.about_privacy_body)) },
                colors = transparentRow(),
            ) { Text(stringResource(R.string.about_privacy)) }
            ListItem(
                supportingContent = { Text(stringResource(R.string.about_license_body)) },
                colors = transparentRow(),
            ) { Text(stringResource(R.string.about_license)) }
            Text(
                stringResource(R.string.about_libraries), Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
            )
            LIBRARIES.forEach { (name, license) ->
                ListItem(supportingContent = { Text(license) }, colors = transparentRow()) { Text(name) }
            }
        }
    }
}

/** Every release's notes, bundled with the app (English only, like the store's). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhatsNewScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val releases = remember(ctx) { releaseNotes(ctx.assets) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about_whats_new)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad).readableWidth(), contentPadding = PaddingValues(16.dp)) {
            releases.forEach { release ->
                item(key = release.version) {
                    Text(
                        stringResource(R.string.about_version, release.version),
                        Modifier.padding(top = 16.dp, bottom = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                    )
                }
                items(release.notes) { note ->
                    Row(Modifier.padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("•", Modifier.clearAndSetSemantics {})
                        Text(note)
                    }
                }
            }
        }
    }
}

/** "Check for updates": asks GitHub when tapped (the start-up check is [Hub.checkForUpdateAtStart]). */
@Composable
private fun UpdateRow(version: String, open: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<UpdateCheck?>(null) }
    ListItem(
        supportingContent = {
            Text(
                when (val f = found) {
                    null -> stringResource(R.string.update_check_body)
                    UpdateCheck.Latest -> stringResource(R.string.update_latest, version)
                    is UpdateCheck.Available -> stringResource(R.string.update_available, f.version)
                    UpdateCheck.Failed -> stringResource(R.string.update_failed)
                },
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        },
        trailingContent = {
            val page = (found as? UpdateCheck.Available)?.page
            val checkingLabel = stringResource(R.string.update_checking)
            when {
                checking -> CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = checkingLabel })
                page != null -> FilledTonalButton(onClick = { open(page) }) { Text(stringResource(R.string.update_open)) }
            }
        },
        colors = transparentRow(),
        modifier = Modifier.clickable(enabled = !checking, role = Role.Button) {
            checking = true
            scope.launch { found = checkForUpdate(Hub.http, version, LATEST_RELEASE_URL); checking = false }
        },
    ) { Text(stringResource(R.string.update_check)) }
}

@Composable
private fun LinkRow(title: Int, body: String, onClick: () -> Unit) = ListItem(
    supportingContent = { Text(body) },
    colors = transparentRow(),
    modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
) { Text(stringResource(title)) }

/** Opens a link in the browser, or says no app can. */
@Composable
internal fun rememberOpenLink(): (String) -> Unit {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val snack = LocalSnackbar.current
    return { url ->
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            snack.say(res.getString(R.string.no_app))
        }
    }
}

/** The app's version name ("0.8.1"). */
@Composable
internal fun appVersion(): String {
    val ctx = LocalContext.current
    return remember(ctx) { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty() }
}

@Composable
private fun transparentRow() = ListItemDefaults.colors(containerColor = Color.Transparent)
