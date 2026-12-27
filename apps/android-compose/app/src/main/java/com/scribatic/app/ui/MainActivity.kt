package com.scribatic.app.ui

import android.Manifest
import android.content.ClipData
import android.content.Intent
import androidx.core.content.FileProvider
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.graphics.Color
import com.scribatic.app.audio.KeepRecordings
import com.scribatic.app.audio.SpeakerIdentification
import com.scribatic.app.engine.Backup
import com.scribatic.app.share.ShareFiles
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.scribatic.app.engine.DeviceStatus
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FabPosition
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.height
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.scribatic.app.R
import com.scribatic.app.engine.NoteDetail
import com.scribatic.app.ext.Extensions
import com.scribatic.app.engine.NoteSummary
import com.scribatic.app.engine.SpeakerLabel
import com.scribatic.app.engine.TranscriptSegment
import com.scribatic.app.ui.theme.Scribatic
import com.scribatic.app.ui.theme.ScribaticTheme
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

internal fun clock(ms: Long): String = DateUtils.formatElapsedTime(ms / 1000)

private fun speakersLabel(count: Int) = if (count == 1) "1 speaker" else "$count speakers"

/**
 * Single-activity host. The activity owns nothing but the window; all engine
 * state lives in [TranscriptionViewModel] so a configuration change never
 * re-mmaps a multi-hundred-megabyte model.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Explicit rather than implicit. From Android 15 an app targeting SDK 35
        // is laid out edge to edge whether it asks or not; declaring it here
        // means older versions behave the same way instead of the layout
        // depending on which OS it lands on.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            // The same view model the screens use: it is scoped to the activity.
            val theme by viewModel<TranscriptionViewModel>().uiState.map { it.theme }.collectAsState("system")
            val dark = when (theme) {
                "light" -> false
                "dark" -> true
                else -> isSystemInDarkTheme()
            }
            // The status and navigation bar icons follow the app's theme, not
            // the phone's, once the two can differ. The scrims are the defaults.
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF),
                        android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b),
                    ) { dark },
                )
                onDispose {}
            }
            ScribaticTheme(dark) {
                Surface(modifier = Modifier.fillMaxSize(), color = Scribatic.colors.paper) {
                    ScribaticApp()
                }
            }
        }
    }
}

@Composable
private fun ScribaticApp(viewModel: TranscriptionViewModel = viewModel()) {
    // State is hoisted out of the engine and observed as an immutable snapshot,
    // so recomposition never blocks on a native call.
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(Unit) { viewModel.prepare() }

    BackHandler(enabled = state.screen != Screen.Notes) { viewModel.back() }

    // The share sheet. The app itself sends nothing anywhere: this hands text
    // or a file to whichever app the user picks, and that app does the
    // sending — which is why sharing needs no INTERNET permission.
    LaunchedEffect(state.share) {
        val share = state.share ?: return@LaunchedEffect
        val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, share.subject)
        val title = when (share) {
            is ShareRequest.Text -> {
                send.type = "text/plain"
                send.putExtra(Intent.EXTRA_TEXT, share.text)
                // As a .txt file too. The chooser offers every app that takes
                // text/plain, and file managers and drives among them need a
                // file ("can't save this file" otherwise); messaging and
                // email apps take the text.
                val file = ShareFiles.target(context, share.subject, "txt").apply { writeText(share.text) }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
                send.putExtra(Intent.EXTRA_STREAM, uri)
                send.clipData = ClipData.newRawUri(file.name, uri)
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                "Share transcript"
            }
            is ShareRequest.Attachment -> {
                // Read access for the chosen app only, for this one file.
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", share.file)
                send.type = share.mimeType
                send.putExtra(Intent.EXTRA_STREAM, uri)
                send.clipData = ClipData.newRawUri(share.file.name, uri)
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (share.mimeType.startsWith("audio/")) "Share recording" else "Share PDF"
            }
        }
        context.startActivity(Intent.createChooser(send, title))
        viewModel.shareHandled()
    }

    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::messageShown,
            confirmButton = { TextButton(onClick = viewModel::messageShown) { Text("OK") } },
            text = { Text(message) },
        )
    }

    // safeDrawingPadding keeps content clear of the status bar and the gesture
    // pill. Without it the transport row is drawn underneath the navigation bar
    // and the record button cannot be pressed.
    Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
        when (val screen = state.screen) {
            Screen.Models -> ModelsScreen(state, viewModel)
            Screen.Notes -> NotesScreen(state, viewModel)
            Screen.Recorder -> RecorderScreen(state, viewModel)
            is Screen.Note -> NoteScreen(screen.id, state, viewModel)
            is Screen.Extension -> Extensions.screens.getOrNull(screen.index)?.Content(viewModel) { viewModel.back() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun barColors(): TopAppBarColors {
    val c = Scribatic.colors
    return TopAppBarDefaults.topAppBarColors(
        containerColor = c.paper,
        scrolledContainerColor = c.paper,
        titleContentColor = c.ink,
        navigationIconContentColor = c.ink,
        actionIconContentColor = c.ink,
    )
}

@Composable
private fun BackButton(label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(Icons.back, contentDescription = label) }
}

// -- Notes list ---------------------------------------------------------------------

private data class DayGroup(val title: String, val notes: List<NoteSummary>)

private fun groupByDay(notes: List<NoteSummary>): List<DayGroup> {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val thisYear = DateTimeFormatter.ofPattern("EEEE d MMMM")
    val otherYear = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy")
    return notes
        .groupBy { Instant.ofEpochSecond(it.createdAtSeconds).atZone(zone).toLocalDate() }
        .map { (day, dayNotes) ->
            val title = when (day) {
                today -> "Today"
                today.minusDays(1) -> "Yesterday"
                else -> day.format(if (day.year == today.year) thisYear else otherYear)
            }
            DayGroup(title, dayNotes)
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesScreen(state: TranscriptUiState, viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    // The system picker: the app reads only the file the user chooses.
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importAudio(uri)
    }
    state.importingAudio?.let { step ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Importing audio") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                    Text(step)
                }
            },
            confirmButton = {},
        )
    }
    state.recordingCaution?.let { caution ->
        AlertDialog(
            onDismissRequest = viewModel::dismissCaution,
            title = { Text("Record anyway?") },
            text = { Text(caution) },
            confirmButton = { TextButton(onClick = viewModel::openRecorder) { Text("Record") } },
            dismissButton = { TextButton(onClick = viewModel::dismissCaution) { Text("Cancel") } },
        )
    }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val clipboard = LocalClipboardManager.current
    var pendingDelete by remember { mutableStateOf<NoteSummary?>(null) }
    val stopped = state.failure != null && state.notes.isEmpty()

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = c.paper,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            LargeTopAppBar(
                title = { Text("Notes") },
                actions = {
                    Extensions.screens.forEachIndexed { index, screen ->
                        IconButton(onClick = { viewModel.openExtension(index) }) {
                            Icon(screen.icon, contentDescription = screen.title)
                        }
                    }
                    IconButton(
                        enabled = state.phase == Phase.READY && state.importingAudio == null,
                        onClick = { importPicker.launch(arrayOf("audio/*")) },
                    ) { Icon(Icons.importAudio, contentDescription = "Import audio") }
                    IconButton(onClick = viewModel::openModels) { Icon(Icons.settings, contentDescription = "Settings") }
                },
                windowInsets = WindowInsets(0),
                colors = barColors(),
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            if (!stopped) {
                // One tap: this opens the recorder, which starts capture.
                RecordButton(
                    stop = false,
                    contentDescription = "New recording",
                    onClick = viewModel::requestRecording,
                    enabled = state.phase == Phase.READY,
                    floating = true,
                )
            }
        },
        floatingActionButtonPosition = FabPosition.Center,
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                stopped -> EmptyState(
                    title = "Engine stopped",
                    body = state.failure.orEmpty(),
                    failure = true,
                ) {
                    PrimaryButton("Try again", viewModel::prepare, icon = Icons.retry)
                    TextButton(onClick = { clipboard.setText(AnnotatedString(state.failure.orEmpty())) }) {
                        Icon(Icons.copy, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text("Copy details", modifier = Modifier.padding(start = 8.dp))
                    }
                }
                state.phase == Phase.STARTING -> Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(color = c.accent, trackColor = c.fillSecondary)
                    Text("Preparing", style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
                }
                state.notes.isEmpty() -> EmptyState(
                    title = "No notes yet",
                    body = "Record a conversation and it appears here, transcribed on this device with each speaker marked.",
                    aside = "Nothing is uploaded.",
                )
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 128.dp)) {
                    groupByDay(state.notes).forEach { group ->
                        item(key = "day-${group.title}") {
                            SectionHeader(group.title, if (group.notes.size == 1) "1 note" else "${group.notes.size} notes")
                        }
                        items(group.notes, key = { it.id }) { note ->
                            SwipeableNoteRow(note, onOpen = { viewModel.openNote(note.id) }, onDelete = { pendingDelete = note })
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { note ->
        ConfirmDeleteNote(onConfirm = { pendingDelete = null; viewModel.deleteNote(note.id) }, onDismiss = { pendingDelete = null })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeableNoteRow(note: NoteSummary, onOpen: () -> Unit, onDelete: () -> Unit) {
    val c = Scribatic.colors
    // The swipe asks, it never deletes: the row snaps back and the same
    // confirmation as the note screen decides.
    val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
        if (value == SwipeToDismissBoxValue.EndToStart) onDelete()
        false
    })
    SwipeToDismissBox(
        state = swipe,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Row(
                Modifier.fillMaxSize().background(c.danger).padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.delete, contentDescription = null, tint = c.onAccent)
                Text("Delete", style = MaterialTheme.typography.labelLarge, color = c.onAccent)
            }
        },
    ) {
        NoteRow(note, onOpen)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteRow(note: NoteSummary, onClick: () -> Unit) {
    val c = Scribatic.colors
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().background(c.paper)) {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    DateFormat.getTimeFormat(context).format(Date(note.createdAtSeconds * 1000)),
                    style = MaterialTheme.typography.titleMedium,
                    color = c.ink,
                    modifier = Modifier.weight(1f),
                )
                MetaChip(Icons.duration, clock(note.durationMs))
            }
            if (note.preview.isNotEmpty()) {
                Text(
                    note.preview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.inkMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (note.speakerCount > 0 || !note.hasAudio) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (note.speakerCount > 0) MetaChip(Icons.speakers, speakersLabel(note.speakerCount))
                    // Worth showing in the list: the note can no longer be played
                    // or have its speakers re-identified.
                    if (!note.hasAudio) MetaChip(null, "Audio deleted", painterRes = R.drawable.ic_waveform_slash)
                }
            }
        }
        HorizontalDivider(color = c.line)
    }
}

@Composable
private fun ConfirmDeleteNote(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete this note?") },
        text = { Text("The transcript, the speaker names and the recording are all removed from this device.") },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Delete note", color = Scribatic.colors.danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// -- Model setup ------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelsScreen(state: TranscriptUiState, viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    val context = LocalContext.current
    var confirmLeaveOut by remember { mutableStateOf<ModelRow?>(null) }
    var choosingLanguage by remember { mutableStateOf(false) }
    var speakers by remember { mutableStateOf(SpeakerIdentification.current(context)) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    // Play's own "download over mobile data?" sheet; the result arrives as pack
    // state updates, so nothing is done with it here.
    val playConfirm = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {}
    val wantedBytes = state.models.filter { it.wanted }.sumOf { it.bytes }
    val engineRunning = state.phase in setOf(Phase.READY, Phase.RECORDING, Phase.PAUSED, Phase.PROCESSING)

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = c.paper,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            LargeTopAppBar(
                // Settings once running (models, storage, backup); only the
                // models while they are first being set up.
                title = { Text(if (engineRunning) "Settings" else "Models") },
                navigationIcon = { if (engineRunning) BackButton("Back to notes") { viewModel.back() } },
                windowInsets = WindowInsets(0),
                colors = barColors(),
                scrollBehavior = scroll,
            )
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = c.line)
                Column(
                    modifier = Modifier.fillMaxWidth().background(c.paper).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    state.playStatus?.let {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = c.accent, trackColor = c.lineStrong)
                            Text(it, style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
                        }
                    }
                    if (state.playNeedsConfirmation) {
                        SecondaryButton("Continue in Google Play", { viewModel.confirmPlayDownload(playConfirm) }, Modifier.fillMaxWidth())
                    }
                    // The models come only from Google Play: nothing else hosts them.
                    if (state.storeUnavailable) {
                        Text("Google Play download unavailable", style = MaterialTheme.typography.titleSmall, color = c.ink)
                        Text(
                            if (state.playDelivery) "The models couldn't be downloaded from Google Play. Check the connection, then try again."
                            else "This copy of Scribatic wasn't installed from Google Play, so it can't download its models. Install it from Google Play.",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.inkMuted,
                        )
                        if (state.playDelivery) {
                            SecondaryButton("Try again", viewModel::retryPlayDelivery, Modifier.fillMaxWidth())
                        }
                    }
                    PrimaryButton(
                        "Continue",
                        viewModel::continueFromModels,
                        Modifier.fillMaxWidth(),
                        enabled = state.modelsReady,
                    )
                }
            }
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item {
                Text(
                    "Scribatic runs entirely on this phone, so it needs these models. Google Play " +
                        "downloads them for you; the app itself never connects to the internet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                SectionHeader("Transcription")
                Row(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceRaised)
                        .clickable(onClickLabel = "Choose the spoken language") { choosingLanguage = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.language, contentDescription = null, tint = c.inkMuted)
                    Column(Modifier.weight(1f)) {
                        Text(languageName(state.spokenLanguage), style = MaterialTheme.typography.bodyLarge, color = c.ink)
                        Text(
                            languageSummary(state.spokenLanguage, state.betaLanguages),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.inkMuted,
                        )
                    }
                }
                Column(
                    Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 8.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceRaised)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text("Identify speakers", style = MaterialTheme.typography.bodyLarge, color = c.ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        SpeakerIdentification.entries.forEach { option ->
                            FilterChip(
                                selected = speakers == option,
                                onClick = {
                                    speakers = option
                                    SpeakerIdentification.set(context, option)
                                },
                                label = { Text(option.label) },
                            )
                        }
                    }
                    Text(speakers.explanation, style = MaterialTheme.typography.bodySmall, color = c.inkMuted, modifier = Modifier.padding(top = 8.dp))
                }
                SectionHeader("Appearance")
                Column(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceRaised)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text("Theme", style = MaterialTheme.typography.bodyLarge, color = c.ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (value, label) ->
                            FilterChip(
                                selected = state.theme == value,
                                onClick = { viewModel.setTheme(value) },
                                label = { Text(label) },
                            )
                        }
                    }
                    if (state.theme == "system") {
                        Text("Follows this phone's light or dark setting.", style = MaterialTheme.typography.bodySmall, color = c.inkMuted, modifier = Modifier.padding(top = 8.dp))
                    }
                }
                SectionHeader("Models", "${Formatter.formatShortFileSize(context, wantedBytes)} selected")
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceRaised)) {
                    state.models.forEachIndexed { index, row ->
                        ModelRowView(row) { wanted ->
                            if (wanted) viewModel.setModelWanted(row.spec, true) else confirmLeaveOut = row
                        }
                        if (index < state.models.lastIndex) HorizontalDivider(color = c.line)
                    }
                }
            }
            item { StorageSection(viewModel) }
            if (viewModel.canBackUp) item { BackupSection(state, viewModel) }
            item { LicencesSection() }
        }
    }

    if (choosingLanguage) {
        AlertDialog(
            onDismissRequest = { choosingLanguage = false },
            title = { Text("Spoken language") },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(listOf(AUTO_LANGUAGE) + spokenLanguages.sortedBy { languageName(it) }) { code ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    choosingLanguage = false
                                    viewModel.setSpokenLanguage(code)
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = code == state.spokenLanguage, onClick = null)
                            Text(languageName(code), modifier = Modifier.padding(start = 12.dp), color = c.ink)
                            languageLevel(code, state.betaLanguages)?.let { level ->
                                Text(level, modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = c.inkMuted)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choosingLanguage = false }) { Text("Cancel") } },
        )
    }

    confirmLeaveOut?.let { row ->
        AlertDialog(
            onDismissRequest = { confirmLeaveOut = null },
            title = { Text("Leave out ${row.spec.title.lowercase()}?") },
            text = {
                Text(
                    row.spec.withoutIt +
                        if (row.installed) " Its ${Formatter.formatShortFileSize(context, row.bytes)} is removed from this phone." else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeaveOut = null
                    viewModel.setModelWanted(row.spec, false)
                }) { Text("Leave it out", color = c.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmLeaveOut = null }) { Text("Keep it") } },
        )
    }
}

@Composable
private fun ModelRowView(row: ModelRow, onWantedChange: (Boolean) -> Unit) {
    val c = Scribatic.colors
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.spec.title, style = MaterialTheme.typography.titleMedium, color = c.ink)
            Text(row.spec.purpose, style = MaterialTheme.typography.bodyMedium, color = c.inkMuted)
            Text(
                "${row.files.joinToString(" + ")} · ${Formatter.formatShortFileSize(context, row.bytes)}",
                style = MaterialTheme.typography.labelMedium,
                color = c.inkSoft,
            )
            when {
                row.installed -> MetaChip(Icons.installed, "Installed", color = c.success)
                row.wanted -> Text("Needed", style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
                else -> Text("Left out", style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
            }
        }
        if (row.spec.required) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.lock, contentDescription = null, tint = c.inkMuted, modifier = Modifier.size(14.dp))
                Text("Required", style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
            }
        } else {
            Switch(checked = row.wanted, onCheckedChange = onWantedChange)
        }
    }
}

// -- Recorder -----------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecorderScreen(state: TranscriptUiState, viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    // The microphone, and on Android 13+ notifications too, so the "Recording"
    // notification that keeps capture going in the background is visible.
    // Only the microphone is needed to start: a declined notification leaves
    // the service running with its notification in the task manager instead.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results -> if (results[Manifest.permission.RECORD_AUDIO] == true) viewModel.startRecording() }
    val start = {
        fun missing(permission: String) =
            context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        val needed = buildList {
            if (missing(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && missing(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Manifest.permission.RECORD_AUDIO in needed) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            viewModel.startRecording()
            if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
        }
    }
    val listState = rememberLazyListState()
    val capturing = state.phase == Phase.RECORDING || state.phase == Phase.PAUSED || state.phase == Phase.PROCESSING

    // The notes list's record button opens this screen; one tap should be
    // enough to start, so capture begins as soon as it appears.
    LaunchedEffect(Unit) { if (state.phase == Phase.READY) start() }

    LaunchedEffect(state.phase) {
        when (state.phase) {
            Phase.RECORDING, Phase.PROCESSING -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            Phase.PAUSED -> haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            else -> Unit
        }
    }

    // Follow the words as they arrive.
    LaunchedEffect(state.segments.size) {
        if (state.segments.isNotEmpty()) listState.animateScrollToItem(state.segments.lastIndex)
    }

    Scaffold(
        containerColor = c.paper,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text("New recording", style = MaterialTheme.typography.titleMedium) },
                // Leaving mid-recording would orphan the capture; Stop saves it.
                navigationIcon = { if (!capturing) BackButton("Back to notes") { viewModel.back() } },
                windowInsets = WindowInsets(0),
                colors = barColors(),
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.failure != null -> EmptyState("Engine stopped", state.failure, failure = true)
                    state.segments.isEmpty() -> EmptyState(
                        if (state.phase == Phase.READY) "Ready to record" else "Listening",
                        "Speech is transcribed on this device and appears here — nothing is uploaded, " +
                            "and the microphone is only open while you are recording. When you stop, " +
                            "Scribatic works out who said what.",
                    )
                    else -> LazyColumn(state = listState, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                        items(state.segments) { segment -> LiveSegment(segment) }
                    }
                }
            }
            TransportBar(state, viewModel, start)
        }
    }
}

@Composable
private fun LiveSegment(segment: TranscriptSegment) {
    val c = Scribatic.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(clock(segment.startMs), style = MaterialTheme.typography.labelMedium, color = c.inkSoft)
        Text(segment.text, style = MaterialTheme.typography.bodyLarge, color = c.ink)
    }
}

/**
 * Status and controls, in thumb reach. Which controls exist is driven entirely
 * by the phase, so a button is never shown in a state where it would do nothing.
 */
@Composable
private fun TransportBar(state: TranscriptUiState, viewModel: TranscriptionViewModel, start: () -> Unit) {
    val c = Scribatic.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            .background(c.surfaceRaised)
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatusPill(state.phase, state.label)
            Box(Modifier.weight(1f))
            if (state.segments.isNotEmpty()) {
                val language = when {
                    state.sessionLanguage.isNotEmpty() -> languageName(state.sessionLanguage)
                    state.spokenLanguage == AUTO_LANGUAGE -> "Detecting language"
                    else -> languageName(state.spokenLanguage)
                }
                val lines = if (state.segments.size == 1) "1 line" else "${state.segments.size} lines"
                Text(
                    "$language · $lines",
                    style = MaterialTheme.typography.labelMedium,
                    color = c.inkMuted,
                )
            }
        }
        when (state.phase) {
            Phase.STARTING, Phase.FAILED, Phase.PROCESSING -> Unit
            Phase.READY -> LabelledControl("Record") {
                RecordButton(stop = false, contentDescription = "Record", onClick = start)
            }
            // Bottom-aligned, so the labels under the two sizes of button share a line.
            Phase.RECORDING, Phase.PAUSED -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    if (state.phase == Phase.RECORDING) {
                        LabelledControl("Pause") { RoundButton(Icons.pause, "Pause", viewModel::pauseRecording) }
                    } else {
                        LabelledControl("Resume") { RoundButton(Icons.play, "Resume", viewModel::resumeRecording) }
                    }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    LabelledControl("Stop") {
                        RecordButton(stop = true, contentDescription = "Stop and save", onClick = viewModel::stopRecording)
                    }
                }
                Box(Modifier.weight(1f))
            }
        }
    }
}

// -- Note -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun NoteScreen(id: Long, state: TranscriptUiState, viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    val note = state.note
    var menu by remember { mutableStateOf(false) }
    var shareMenu by remember { mutableStateOf(false) }
    var recordingFormat by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<SpeakerLabel?>(null) }
    var confirmDeleteRecording by remember { mutableStateOf(false) }
    var confirmDeleteNote by remember { mutableStateOf(false) }
    var identifyMenu by remember { mutableStateOf(false) }
    /** Choosing the language to transcribe the recording in again. */
    var languageMenu by remember { mutableStateOf(false) }
    var blockMenu by remember { mutableStateOf<TranscriptBlock?>(null) }
    var merging by remember { mutableStateOf(false) }
    var speakersPanel by remember { mutableStateOf(false) }
    /** The card whose actions are showing, and the one being corrected. */
    var cardMenu by remember { mutableStateOf<TranscriptBlock?>(null) }
    var editing by remember { mutableStateOf<TranscriptBlock?>(null) }
    /** Speakers again or the accurate pass, waiting on an OK to drop corrections. */
    var pendingRebuild by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val snackbar = remember { SnackbarHostState() }

    fun rebuild(label: String, action: () -> Unit) {
        if ((note?.corrections ?: 0) > 0) pendingRebuild = label to action else action()
    }

    fun togglePlay(block: TranscriptBlock) {
        if (note == null) return
        if (state.playingSpan == block.startMs) viewModel.stopPlayback()
        else viewModel.play(note, block.startMs, block.endMs)
    }

    val correction = state.lastCorrection
    LaunchedEffect(correction) {
        if (correction != null) {
            val result = snackbar.showSnackbar("Text corrected", actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) viewModel.undoCorrection() else viewModel.dismissCorrection()
        }
    }

    Scaffold(
        containerColor = c.paper,
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BackButton("Back to notes") { viewModel.back() } },
                actions = {
                    if (note != null) {
                        Box {
                            IconButton(enabled = !state.busy, onClick = { shareMenu = true }) {
                                Icon(Icons.share, contentDescription = "Share")
                            }
                            DropdownMenu(expanded = shareMenu, onDismissRequest = { shareMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Share transcript") },
                                    leadingIcon = { Icon(Icons.share, contentDescription = null) },
                                    onClick = {
                                        shareMenu = false
                                        viewModel.share(id, anonymise = false)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Share as PDF") },
                                    leadingIcon = { Icon(Icons.sharePdf, contentDescription = null) },
                                    onClick = {
                                        shareMenu = false
                                        viewModel.sharePdf(id)
                                    },
                                )
                                if (note.speakerCount > 0) {
                                    DropdownMenuItem(
                                        text = { Text("Share without names") },
                                        leadingIcon = { Icon(Icons.shareWithoutNames, contentDescription = null) },
                                        onClick = {
                                            shareMenu = false
                                            viewModel.share(id, anonymise = true)
                                        },
                                    )
                                }
                                if (note.audioPath != null) {
                                    HorizontalDivider(color = c.line)
                                    DropdownMenuItem(
                                        text = { Text("Share recording…") },
                                        leadingIcon = { Icon(Icons.shareRecording, contentDescription = null) },
                                        onClick = {
                                            shareMenu = false
                                            recordingFormat = true
                                        },
                                    )
                                }
                            }
                        }
                        Box {
                            IconButton(enabled = !state.busy, onClick = { menu = true }) {
                                Icon(Icons.more, contentDescription = "More")
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                val danger = MenuDefaults.itemColors(textColor = c.danger, leadingIconColor = c.danger)
                                if (note.audioPath != null && state.canIdentifySpeakers) {
                                    DropdownMenuItem(
                                        text = { Text(if (note.speakerCount > 0) "Identify speakers again…" else "Identify speakers…") },
                                        leadingIcon = { Icon(Icons.identifySpeakers, contentDescription = null) },
                                        onClick = {
                                            menu = false
                                            identifyMenu = true
                                        },
                                    )
                                }
                                // The way out of a language detected wrongly.
                                if (note.audioPath != null && state.canRefine && state.finishingNoteId != id) {
                                    DropdownMenuItem(
                                        text = { Text("Transcribe again in…") },
                                        leadingIcon = { Icon(Icons.language, contentDescription = null) },
                                        onClick = {
                                            menu = false
                                            languageMenu = true
                                        },
                                    )
                                }
                                if (note.audioPath != null && (state.canIdentifySpeakers || state.canRefine)) {
                                    HorizontalDivider(color = c.line)
                                }
                                if (note.audioPath != null) {
                                    DropdownMenuItem(
                                        text = { Text("Delete recording…") },
                                        leadingIcon = { Icon(painterResource(R.drawable.ic_waveform_slash), contentDescription = null) },
                                        colors = danger,
                                        onClick = {
                                            menu = false
                                            confirmDeleteRecording = true
                                        },
                                    )
                                }
                                if (note.segments.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text(if (note.isLecture) "Show as a discussion" else "Show as a lecture") },
                                        leadingIcon = { Icon(if (note.isLecture) Icons.speakers else Icons.lecture, contentDescription = null) },
                                        onClick = {
                                            menu = false
                                            viewModel.setLayout(id, if (note.isLecture) "discussion" else "lecture")
                                        },
                                    )
                                    HorizontalDivider(color = c.line)
                                }
                                DropdownMenuItem(
                                    text = { Text("Delete note…") },
                                    leadingIcon = { Icon(Icons.delete, contentDescription = null) },
                                    colors = danger,
                                    onClick = {
                                        menu = false
                                        confirmDeleteNote = true
                                    },
                                )
                            }
                        }
                    }
                },
                windowInsets = WindowInsets(0),
                colors = barColors(),
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (note == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = c.accent, trackColor = c.fillSecondary)
            } else {
                NoteBody(
                    note = note,
                    busy = if (state.busy) state.busyStep ?: "Working…" else null,
                    playing = state.playingNoteId == id,
                    playheadMs = if (state.playheadNoteId == id) state.playheadMs else 0,
                    onPlay = { viewModel.togglePlayback(note) },
                    onSeek = { viewModel.seek(note, it) },
                    onSpeakers = { speakersPanel = true },
                    extras = { Extensions.noteSections.forEach { section -> section.Content(note, viewModel) } },
                    finishing = if (state.finishingNoteId == id) state.finishingStep to state.finishingProgress else null,
                    canImprove = state.canRefine && !note.refined && note.audioPath != null && state.finishingNoteId != id,
                    onImprove = { rebuild("Improve transcript") { viewModel.finishNote(id) } },
                    onBlockSpeaker = { blockMenu = it },
                    playingSpan = if (state.playingNoteId == id) state.playingSpan else null,
                    onPlayCard = { togglePlay(it) },
                    onCard = { cardMenu = it },
                    focusMs = state.focusMs,
                    onFocused = viewModel::focusShown,
                )
            }
        }
    }

    renaming?.let { speaker ->
        var name by remember(speaker) { mutableStateOf(speaker.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Name this speaker") },
            text = {
                Column {
                    Text(
                        "Only on this device, and only for this note. Leave it empty to go back to the numbered label.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        placeholder = { Text(speaker.displayName) },
                        singleLine = true,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    renaming = null
                    viewModel.renameSpeaker(id, speaker.index, name)
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    if (languageMenu && note != null) {
        AlertDialog(
            onDismissRequest = { languageMenu = false },
            title = { Text("Transcribe again in…") },
            text = {
                Column {
                    Text(
                        "This note was transcribed as ${languageName(note.language)}. Choose the language that " +
                            "was spoken, and the recording is transcribed again in it.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.inkMuted,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        // English first: it is the one a wrong guess was most likely meant to be.
                        items(listOf("en") + spokenLanguages.filter { it != "en" }.sortedBy { languageName(it) }) { code ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        languageMenu = false
                                        rebuild("Transcribe again") { viewModel.finishNote(id, code) }
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = code == note.language, onClick = null)
                                Text(languageName(code), modifier = Modifier.padding(start = 12.dp), color = c.ink)
                                languageLevel(code, state.betaLanguages)?.let { level ->
                                    Text(level, modifier = Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = c.inkMuted)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { languageMenu = false }) { Text("Cancel") } },
        )
    }

    if (identifyMenu) {
        AlertDialog(
            onDismissRequest = { identifyMenu = false },
            title = { Text("How many people were talking?") },
            text = {
                Column {
                    (listOf(0) + (2..6)).forEach { count ->
                        TextButton(onClick = {
                            identifyMenu = false
                            rebuild("Identify speakers") { viewModel.identifySpeakers(id, count) }
                        }) { Text(if (count == 0) "Work it out" else "$count people") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { identifyMenu = false }) { Text("Cancel") } },
        )
    }

    blockMenu?.let { block ->
        val current = note?.speakers?.firstOrNull { it.index == block.speaker }
        AlertDialog(
            onDismissRequest = { blockMenu = null },
            title = { Text(current?.displayName ?: "Speaker") },
            text = {
                Column {
                    Text("Who said this part?", style = MaterialTheme.typography.bodyMedium, color = c.inkMuted)
                    note?.speakers?.filter { it.index != block.speaker }?.forEach { other ->
                        TextButton(onClick = {
                            blockMenu = null
                            viewModel.setBlockSpeaker(id, block.segmentIds, other.index)
                        }) {
                            SpeakerAvatar(speakerInitials(other, other.index), other.index, Modifier.size(28.dp))
                            Text(other.displayName, modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                    TextButton(onClick = {
                        blockMenu = null
                        viewModel.setBlockSpeaker(id, block.segmentIds, -1)
                    }) { Text("Someone new") }
                    // Not just this part: everything one label said is another's.
                    if (current != null) {
                        note.speakers.filter { it.index != block.speaker }.forEach { other ->
                            TextButton(onClick = {
                                blockMenu = null
                                viewModel.mergeSpeakers(id, listOf(other.index, current.index), other.index)
                            }) { Text("Everything ${current.displayName} said is ${other.displayName}") }
                        }
                    }
                    if (current != null) {
                        HorizontalDivider(color = c.line)
                        TextButton(onClick = {
                            blockMenu = null
                            renaming = current
                        }) { Text("Rename ${current.displayName}…") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { blockMenu = null }) { Text("Cancel") } },
        )
    }

    if (speakersPanel && note != null) {
        AlertDialog(
            onDismissRequest = { speakersPanel = false },
            title = { Text("Speakers") },
            text = {
                Column {
                    note.speakers.forEach { speaker ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClickLabel = "Rename") {
                                    speakersPanel = false
                                    renaming = speaker
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SpeakerAvatar(speakerInitials(speaker, speaker.index), speaker.index, Modifier.size(28.dp))
                            Text(speaker.displayName, modifier = Modifier.padding(start = 12.dp).weight(1f), color = c.ink)
                            Icon(Icons.edit, contentDescription = null, tint = c.inkMuted, modifier = Modifier.size(18.dp))
                        }
                    }
                    Text(
                        "Tap a name to change it. To change who said one part, tap that part's speaker icon.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.inkMuted,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    if (note.audioPath != null && state.canIdentifySpeakers) {
                        TextButton(onClick = {
                            speakersPanel = false
                            identifyMenu = true
                        }) { Text("Set how many people were talking…") }
                    }
                    if (note.speakers.size >= 2) {
                        TextButton(onClick = {
                            speakersPanel = false
                            merging = true
                        }) { Text("Merge speakers…") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { speakersPanel = false }) { Text("Done") } },
        )
    }

    cardMenu?.let { block ->
        val playing = state.playingNoteId == id && state.playingSpan == block.startMs
        // Finishing rebuilds the transcript from recognition, so a correction
        // made meanwhile would be lost: none until it is done.
        val finishing = state.finishingNoteId == id
        AlertDialog(
            onDismissRequest = { cardMenu = null },
            title = { Text(clock(block.startMs)) },
            text = {
                Column {
                    TextButton(enabled = !finishing, onClick = {
                        cardMenu = null
                        editing = block
                    }) { Text(if (finishing) "Edit text (once this note is finished)" else "Edit text") }
                    if (note?.audioPath != null) {
                        TextButton(onClick = {
                            cardMenu = null
                            togglePlay(block)
                        }) { Text(if (playing) "Stop" else "Play this part") }
                    }
                    if (block.edited && !finishing) {
                        TextButton(onClick = {
                            cardMenu = null
                            viewModel.restoreText(id, block.segmentIds)
                        }) { Text("Restore original") }
                    }
                    if (note?.isLecture == false && block.speaker >= 0) {
                        TextButton(onClick = {
                            cardMenu = null
                            blockMenu = block
                        }) { Text("Change speaker…") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { cardMenu = null }) { Text("Cancel") } },
        )
    }

    editing?.let { block ->
        var text by remember(block) { mutableStateOf(block.text) }
        val trimmed = text.trim()
        val playing = state.playingNoteId == id && state.playingSpan == block.startMs
        AlertDialog(
            onDismissRequest = { if (trimmed == block.text) editing = null },
            title = { Text("Edit text") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(clock(block.startMs), style = MaterialTheme.typography.labelMedium, color = c.inkSoft, modifier = Modifier.weight(1f))
                        if (note?.audioPath != null) {
                            TextButton(onClick = { togglePlay(block) }) { Text(if (playing) "Stop" else "Play this part") }
                        }
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    )
                    Text(
                        "Only the words change. The recording and its timing stay as they were.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.inkSoft,
                    )
                    if (block.edited) {
                        HorizontalDivider(color = c.line)
                        Text("As recognised", style = MaterialTheme.typography.labelMedium, color = c.inkMuted)
                        Text(block.original, style = MaterialTheme.typography.bodySmall, color = c.inkMuted)
                        TextButton(onClick = {
                            editing = null
                            viewModel.restoreText(id, block.segmentIds)
                        }) { Text("Restore original", color = c.danger) }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = trimmed.isNotEmpty() && trimmed != block.text, onClick = {
                    editing = null
                    viewModel.editText(id, block.segmentIds, trimmed, block.text, block.edited)
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }

    pendingRebuild?.let { (label, action) ->
        val count = note?.corrections ?: 0
        AlertDialog(
            onDismissRequest = { pendingRebuild = null },
            title = { Text("Discard your corrections?") },
            text = {
                Text(
                    "This rebuilds the transcript from the recording, so your " +
                        (if (count == 1) "correction" else "$count corrections") + " to the text will be lost.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRebuild = null
                    action()
                }) { Text(label, color = c.danger) }
            },
            dismissButton = { TextButton(onClick = { pendingRebuild = null }) { Text("Cancel") } },
        )
    }

    if (recordingFormat && note != null) {
        // Sizes from the length: AAC at 48 kbit/s, WAV at 16 kHz × 4 bytes.
        val seconds = note.durationMs / 1000.0
        AlertDialog(
            onDismissRequest = { recordingFormat = false },
            title = { Text("Share recording") },
            text = {
                Column {
                    TextButton(onClick = {
                        recordingFormat = false
                        viewModel.shareRecording(id, compressed = true)
                    }) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("Compressed (M4A)")
                            Text("About ${fileSize(seconds * 6_000)} · plays anywhere", style = MaterialTheme.typography.bodySmall, color = c.inkMuted)
                        }
                    }
                    // Kept compressed once finished: the original WAV is gone.
                    if (note.audioPath?.endsWith(".m4a") == false) {
                        TextButton(onClick = {
                            recordingFormat = false
                            viewModel.shareRecording(id, compressed = false)
                        }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text("Original (WAV)")
                                Text("About ${fileSize(seconds * 64_000)} · as recorded", style = MaterialTheme.typography.bodySmall, color = c.inkMuted)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { recordingFormat = false }) { Text("Cancel") } },
        )
    }

    if (merging && note != null) {
        var selected by remember { mutableStateOf(setOf<Int>()) }
        AlertDialog(
            onDismissRequest = { merging = false },
            title = { Text("Merge speakers") },
            text = {
                Column {
                    Text(
                        "Pick the speakers who are really one person. They take the first one's name.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.inkMuted,
                    )
                    note.speakers.forEach { speaker ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { selected = if (speaker.index in selected) selected - speaker.index else selected + speaker.index }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = speaker.index in selected, onCheckedChange = null)
                            SpeakerAvatar(speakerInitials(speaker, speaker.index), speaker.index, Modifier.padding(start = 8.dp).size(28.dp))
                            Text(speaker.displayName, modifier = Modifier.padding(start = 10.dp), color = c.ink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = selected.size >= 2, onClick = {
                    merging = false
                    viewModel.mergeSpeakers(id, selected.toList(), selected.min())
                }) { Text("Merge") }
            },
            dismissButton = { TextButton(onClick = { merging = false }) { Text("Cancel") } },
        )
    }

    if (confirmDeleteRecording) {
        AlertDialog(
            onDismissRequest = { confirmDeleteRecording = false },
            title = { Text("Delete the recording?") },
            text = {
                Text(
                    "The transcript and speaker names stay. The audio is removed from this device and " +
                        "cannot be played again, and speakers can no longer be re-identified.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteRecording = false
                    viewModel.deleteRecording(id)
                }) { Text("Delete recording", color = c.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteRecording = false }) { Text("Cancel") } },
        )
    }

    if (confirmDeleteNote) {
        ConfirmDeleteNote(
            onConfirm = {
                confirmDeleteNote = false
                viewModel.deleteNote(id)
            },
            onDismiss = { confirmDeleteNote = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteBody(
    note: NoteDetail,
    /** What is being done to the note right now, or null. */
    busy: String?,
    playing: Boolean,
    /** Where the whole recording is, or was stopped: the player's slider. */
    playheadMs: Long,
    onPlay: () -> Unit,
    onSeek: (Long) -> Unit,
    /** The header's "2 speakers": opens the speakers panel. */
    onSpeakers: () -> Unit,
    /** Add-on sections (ext/Extensions.kt), under the player. */
    extras: @Composable () -> Unit,
    /** The step and progress (-1: unknown) while the note is finished after Stop. */
    finishing: Pair<String, Float>?,
    /** Only the live preview is here, and it can be improved. */
    canImprove: Boolean,
    onImprove: () -> Unit,
    onBlockSpeaker: (TranscriptBlock) -> Unit,
    /** The start of the card playing, if one is. */
    playingSpan: Long?,
    onPlayCard: (TranscriptBlock) -> Unit,
    /** A card was tapped: correct it, play it, or change its speaker. */
    onCard: (TranscriptBlock) -> Unit,
    /** A moment to scroll to and mark once, e.g. from a search result. */
    focusMs: Long? = null,
    onFocused: () -> Unit = {},
) {
    val c = Scribatic.colors
    val listState = rememberLazyListState()
    // A discussion is a card per turn, with whose turn it is; a lecture,
    // one voice throughout, is a card per paragraph with no one named.
    val blocks = if (note.isLecture) lectureBlocks(note.segments) else discussionBlocks(note.segments)
    var marked by remember { mutableStateOf<Long?>(null) }
    // The card the player's slider is on, while it is dragged or once the
    // recording has been played or stopped part-way: marked in the transcript,
    // and named under the slider, where a tap goes to it for correcting.
    var dragged by remember { mutableStateOf<Float?>(null) }
    val sliderMs = dragged?.toLong() ?: playheadMs
    val here = if ((dragged != null || playheadMs > 0 || (playing && playingSpan == null)) && blocks.isNotEmpty())
        blocks.indexOfLast { it.startMs <= sliderMs }.coerceAtLeast(0) else -1
    // The card to scroll to, and its key. Taken from focusMs in one effect and
    // shown in another: onFocused() clears focusMs, which restarts the first,
    // and would cancel a scroll still running in it.
    var focus by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    LaunchedEffect(focusMs, blocks.size) {
        val at = focusMs ?: return@LaunchedEffect
        if (blocks.isEmpty()) return@LaunchedEffect
        val index = blocks.indexOfLast { it.startMs <= at }.coerceAtLeast(0)
        focus = index to blocks[index].key
        onFocused()
    }
    LaunchedEffect(focus) {
        val (index, key) = focus ?: return@LaunchedEffect
        // Rows before the cards: header, player, add-on sections, the
        // Transcript heading and the line under it.
        val before = 1 + (if (note.audioPath != null) 1 else 0) +
            (if (Extensions.noteSections.isNotEmpty()) 1 else 0) + 2
        listState.animateScrollToItem(before + index)
        marked = key
        kotlinx.coroutines.delay(2500)
        marked = null
        focus = null
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    note.title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.ink,
                    modifier = Modifier.semantics { heading() },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MetaChip(Icons.duration, clock(note.durationMs))
                    MetaChip(Icons.language, languageName(note.language))
                    // The way into the speakers: out of the transcript's way until wanted.
                    if (note.speakerCount > 0) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(onClickLabel = "Name the speakers, set how many there were, or merge them", onClick = onSpeakers),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MetaChip(Icons.speakers, speakersLabel(note.speakerCount), color = c.accent)
                            Icon(Icons.chevronRight, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
                        }
                    }
                    if (note.audioPath != null) {
                        MetaChip(Icons.audioKept, "Audio kept")
                    } else {
                        MetaChip(null, "Audio deleted", painterRes = R.drawable.ic_waveform_slash)
                    }
                }
                if (busy != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = c.accent, trackColor = c.lineStrong)
                        Text(busy, style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
                    }
                }
                val hasText = note.hasText   // an imported note has no live preview to improve
                if (finishing != null) {
                    val (step, progress) = finishing
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (progress >= 0f) "$step — ${(progress * 100).toInt()}%" else "$step…",
                            style = MaterialTheme.typography.labelLarge,
                            color = c.inkMuted,
                        )
                        if (progress >= 0f) {
                            LinearProgressIndicator(progress = { progress.coerceIn(0.02f, 1f) }, modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.fillSecondary)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.fillSecondary)
                        }
                        Text(
                            when {
                                !hasText -> "The transcript appears here when this is done."
                                !note.refined -> "You're reading the live preview; the final transcript replaces it when this is done."
                                else -> "Each part is marked with who said it when this is done."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = c.inkSoft,
                        )
                    }
                } else if (canImprove) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (hasText) "Live preview" else "No transcript yet", style = MaterialTheme.typography.labelLarge, color = c.inkMuted, modifier = Modifier.weight(1f))
                        TextButton(onClick = onImprove) { Text(if (hasText) "Improve transcript" else "Transcribe") }
                    }
                }
            }
        }

        if (note.audioPath != null) {
            item {
                Row(
                    Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surfaceRaised)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(onClick = onPlay, shape = CircleShape, color = c.ink, contentColor = c.paper, modifier = Modifier.size(44.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (playing) Icons.stop else Icons.play,
                                contentDescription = if (playing) "Stop playback" else "Play recording",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                    // The slider: a word that was not clear is listened to again
                    // from just before it, not from the start of the recording.
                    Column(Modifier.weight(1f)) {
                        val length = maxOf(1L, note.durationMs).toFloat()
                        val at = dragged ?: playheadMs.coerceIn(0L, note.durationMs).toFloat()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (playing) "Playing" else if (at > 0f) "Stopped" else "Play recording",
                                style = MaterialTheme.typography.labelLarge, color = c.ink, modifier = Modifier.weight(1f),
                            )
                            Text("${clock(at.toLong())} / ${clock(note.durationMs)}", style = MaterialTheme.typography.labelMedium, color = c.inkMuted)
                            // Up here, so the words and the slider get the card's whole width.
                            TextButton(onClick = { onSeek(maxOf(0L, playheadMs - 5000)) }, contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.height(32.dp)) {
                                Text("−5 s", color = c.accent)
                            }
                        }
                        // Above the slider: under it, the finger dragging it covers the words.
                        // From the start, not only once the slider moves, so the
                        // slider does not shift under the finger as a drag begins.
                        if (blocks.isNotEmpty()) {
                            val block = blocks[maxOf(here, 0)]
                            val who = if (note.isLecture) "" else (note.speakers.firstOrNull { it.index == block.speaker }?.name?.trim().orEmpty().ifEmpty { "S${block.speaker + 1}" }) + " · "
                            // The sentence within the card, when it has several: a
                            // turn can run a minute, and its first words say little
                            // about what is under the slider.
                            val part = block.segments.lastOrNull { it.startMs <= sliderMs && it.text.isNotEmpty() }
                                ?: block.segments.firstOrNull { it.text.isNotEmpty() }
                            // A chevron, as on the settings rows: without it nothing says
                            // the sentence can be tapped to go to its card.
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(onClickLabel = "Go to this part of the transcript") { focus = maxOf(here, 0) to block.key }
                                    .padding(vertical = 4.dp),
                            ) {
                                Text(
                                    "$who${clock(part?.startMs ?: block.startMs)}  ${part?.text?.trim() ?: block.text}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = c.accent,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(Icons.chevronRight, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
                            }
                        }
                        Slider(
                            value = at,
                            onValueChange = { dragged = it },
                            onValueChangeFinished = { dragged?.let { onSeek(it.toLong()) }; dragged = null },
                            valueRange = 0f..length,
                            colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.fillSecondary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(32.dp)
                                .semantics { contentDescription = "Position in the recording" },
                        )
                    }
                }
            }
        }

        if (Extensions.noteSections.isNotEmpty()) {
            item { extras() }
        }

        item { SectionHeader("Transcript") }
        if (note.segments.isNotEmpty()) {
            item {
                Text(
                    if (note.audioPath != null) "Tap a part to correct its text or play it." else "Tap a part to correct its text.",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.inkSoft,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
                )
            }
        }
        if (note.segments.isEmpty()) {
            item {
                Text(
                    "Nothing was transcribed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.inkMuted,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
        items(blocks, key = { it.key }) { block ->
            val playing = playingSpan == block.startMs
            val onPlay: (() -> Unit)? = if (note.audioPath != null) ({ onPlayCard(block) }) else null
            val isHere = here >= 0 && blocks[here].key == block.key
            Box(
                Modifier
                    .background(if (marked == block.key) c.accent.copy(alpha = 0.12f) else Color.Transparent)
                    // A thin accent line around the card the slider is on, drawn over
                    // the card's own edge: a tint was too faint to find.
                    .drawWithContent {
                        drawContent()
                        if (isHere) {
                            val w = 1.5.dp.toPx()
                            drawRoundRect(
                                color = c.accent,
                                topLeft = Offset(16.dp.toPx() + w / 2, 5.dp.toPx() + w / 2),
                                size = Size(size.width - 32.dp.toPx() - w, size.height - 10.dp.toPx() - w),
                                cornerRadius = CornerRadius(16.dp.toPx() - w / 2),
                                style = Stroke(w),
                            )
                        }
                    },
            ) {
            if (note.isLecture) {
                LectureCard(block, playing, onPlay) { onCard(block) }
            } else {
                DiscussionCard(
                    block,
                    note.speakers.firstOrNull { it.index == block.speaker },
                    playing = playing,
                    onPlay = onPlay,
                    onCard = { onCard(block) },
                ) { onBlockSpeaker(block) }
            }
            }
        }
    }
}

/** "320 KB", "14 MB", "1.2 GB": roughly, for a choice between sizes. */
private fun fileSize(bytes: Double): String = when {
    bytes < 1e6 -> "${maxOf(1, (bytes / 1e3).toInt())} KB"
    bytes < 1e9 -> "${(bytes / 1e6).let { if (it < 10) "%.1f".format(it) else it.toInt().toString() }} MB"
    else -> "${"%.1f".format(bytes / 1e9)} GB"
}

/**
 * How much room is left and what Scribatic keeps: free storage as recording
 * time, the app's own recordings, models and notes, and memory. And when to
 * warn before a recording, as free space runs low.
 */
@Composable
private fun StorageSection(viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    val context = LocalContext.current
    val status = remember { viewModel.deviceStatus() }
    var level by remember { mutableStateOf(DeviceStatus.warningLevel(context)) }
    var keep by remember { mutableStateOf(KeepRecordings.current(context)) }
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    Column {
        SectionHeader("Storage & memory")
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceRaised)) {
            @Composable
            fun row(title: String, value: String, detail: String? = null, warning: Boolean = false) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.bodyLarge, color = c.ink)
                        if (detail != null) {
                            Text(detail, style = MaterialTheme.typography.bodySmall, color = if (warning) c.danger else c.inkMuted)
                        }
                    }
                    Text(value, style = MaterialTheme.typography.labelMedium, color = c.inkMuted)
                }
            }
            row("Free on this phone", size(status.freeBytes), "About ${durationEstimate(status.recordingSecondsLeft)} of recording")
            HorizontalDivider(color = c.line)
            row("Recordings", size(status.recordingsBytes), if (status.recordingCount == 1) "1 recording" else "${status.recordingCount} recordings")
            HorizontalDivider(color = c.line)
            row("Models", size(status.modelsBytes))
            HorizontalDivider(color = c.line)
            row("Notes", size(status.notesBytes))
            HorizontalDivider(color = c.line)
            row(
                "Memory available",
                size(status.availableMemory),
                if (status.lowMemory) "Android reports memory is low" else "of ${size(status.totalMemory)} on this phone",
                warning = status.lowMemory,
            )
            HorizontalDivider(color = c.line)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("Warn before recording below", style = MaterialTheme.typography.bodyLarge, color = c.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    DeviceStatus.WARNING_LEVELS.forEach { bytes ->
                        FilterChip(
                            selected = level == bytes,
                            onClick = {
                                level = bytes
                                DeviceStatus.setWarningLevel(context, bytes)
                            },
                            label = { Text(size(bytes)) },
                        )
                    }
                }
            }
            HorizontalDivider(color = c.line)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("Keep recordings", style = MaterialTheme.typography.bodyLarge, color = c.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    KeepRecordings.entries.forEach { option ->
                        FilterChip(
                            selected = keep == option,
                            onClick = {
                                keep = option
                                viewModel.setKeepRecordings(option)
                            },
                            label = { Text(option.label) },
                        )
                    }
                }
                Text(
                    keep.explanation,
                    style = MaterialTheme.typography.bodySmall,
                    color = c.inkMuted,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        Text(
            "While recording, about 230 MB an hour is needed until the transcript is finished. If storage runs out while recording, it stops and what was recorded is saved.",
            style = MaterialTheme.typography.bodySmall,
            color = c.inkMuted,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
        )
    }
}

/**
 * Backing up to a place the user picks, and restoring. The file is encrypted
 * with a passphrase only the user knows; Scribatic never uploads it, and keeps
 * no copy of the passphrase.
 */
/** The notices for the software and models the app is built on (licenses/ at the repository root). */
@Composable
private fun LicencesSection() {
    val c = Scribatic.colors
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Column {
        SectionHeader("About")
        Row(
            Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(c.surfaceRaised)
                .clickable(onClickLabel = "Show the licences") { open = true }
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Text("Open-source licences", style = MaterialTheme.typography.bodyLarge, color = c.ink)
        }
    }
    if (open) {
        // Paragraphs, so the 380 KB of text is laid out only as it scrolls into view.
        val paragraphs = remember {
            context.assets.open("THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() }.split("\n\n")
        }
        Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize(), color = c.paper) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Open-source licences", style = MaterialTheme.typography.titleMedium, color = c.ink, modifier = Modifier.weight(1f))
                        TextButton(onClick = { open = false }) { Text("Close") }
                    }
                    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        items(paragraphs) { Text(it, style = MaterialTheme.typography.bodySmall, color = c.ink, modifier = Modifier.padding(vertical = 4.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupSection(state: TranscriptUiState, viewModel: TranscriptionViewModel) {
    val c = Scribatic.colors
    var includeRecordings by remember { mutableStateOf(viewModel.backupRecordings) }
    var asking by remember { mutableStateOf<String?>(null) }   // "backup" or "restore"
    var restoreFrom by remember { mutableStateOf<android.net.Uri?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val passphrase = viewModel.pendingPassphrase
        viewModel.pendingPassphrase = null
        if (uri != null && passphrase != null) viewModel.backUp(uri, passphrase, viewModel.backupRecordings)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            restoreFrom = uri
            asking = "restore"
        }
    }
    val busy = state.backupProgress != null

    Column {
        SectionHeader(
            "Backup",
            viewModel.lastBackup.takeIf { it > 0 }?.let { "Last: " + DateFormat.getMediumDateFormat(LocalContext.current).format(Date(it)) },
        )
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceRaised)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Include recordings", style = MaterialTheme.typography.bodyLarge, color = c.ink)
                    Text(
                        "Without them the backup is far smaller, but restored notes can't be played.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.inkMuted,
                    )
                }
                Switch(checked = includeRecordings, onCheckedChange = {
                    includeRecordings = it
                    viewModel.backupRecordings = it
                })
            }
            HorizontalDivider(color = c.line)
            TextButton(enabled = !busy, onClick = { asking = "backup" }, modifier = Modifier.padding(horizontal = 4.dp)) {
                Text("Back up now…")
            }
            HorizontalDivider(color = c.line)
            TextButton(enabled = !busy, onClick = { open.launch(arrayOf("*/*")) }, modifier = Modifier.padding(horizontal = 4.dp)) {
                Text("Restore from a backup…")
            }
            state.backupProgress?.let { progress ->
                HorizontalDivider(color = c.line)
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accent)
                    Text(progress, style = MaterialTheme.typography.labelLarge, color = c.inkMuted)
                }
            }
        }
        Text(
            "You choose where the backup goes: this phone, a drive, or a cloud folder you use. It's encrypted with your " +
                "passphrase, so nobody can read it without that, including Scribatic. If you forget the passphrase, the " +
                "backup can't be opened.",
            style = MaterialTheme.typography.bodySmall,
            color = c.inkMuted,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
        )
    }

    asking?.let { purpose ->
        val confirming = purpose == "backup"
        var first by remember(purpose) { mutableStateOf("") }
        var second by remember(purpose) { mutableStateOf("") }
        val problem = when {
            first.length < Backup.MINIMUM_PASSPHRASE -> "At least ${Backup.MINIMUM_PASSPHRASE} characters."
            confirming && first != second -> "The two don't match."
            else -> null
        }
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (confirming) "Choose a passphrase" else "Open backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = first,
                        onValueChange = { first = it },
                        label = { Text("Passphrase") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    if (confirming) {
                        OutlinedTextField(
                            value = second,
                            onValueChange = { second = it },
                            label = { Text("Again") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                    }
                    Text(
                        if (confirming) "Keep it somewhere safe, such as a password manager. Without it the backup can't be opened, and Scribatic can't recover it."
                        else "The passphrase this backup was made with.",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.inkMuted,
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = problem == null, onClick = {
                    asking = null
                    if (confirming) {
                        viewModel.pendingPassphrase = first
                        create.launch(viewModel.backupFileName())
                    } else {
                        restoreFrom?.let { viewModel.restore(it, first) }
                        restoreFrom = null
                    }
                }) { Text(if (confirming) "Choose where" else "Restore") }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } },
        )
    }
}
