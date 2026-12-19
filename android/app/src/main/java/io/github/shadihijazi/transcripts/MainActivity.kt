package io.github.shadihijazi.transcripts

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val sharedUrl = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        readShare(intent)
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            val colours = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colours) { App(sharedUrl) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readShare(intent)
    }

    private fun readShare(intent: Intent?) {
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        sharedUrl.value = Regex("""https?://\S+""").find(text)?.value ?: text.trim()
    }
}

private sealed interface Screen {
    data object Home : Screen
    data class JobScreen(val job: Job) : Screen
    data class VideoScreen(val job: Job, val video: Video) : Screen
}

@Composable
private fun App(sharedUrl: MutableState<String?>) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    LaunchedEffect(sharedUrl.value) { if (sharedUrl.value != null) screen = Screen.Home }
    BackHandler(screen != Screen.Home) {
        screen = when (val s = screen) {
            is Screen.VideoScreen -> Screen.JobScreen(s.job)
            else -> Screen.Home
        }
    }
    when (val s = screen) {
        Screen.Home -> HomeScreen(sharedUrl) { screen = Screen.JobScreen(it) }
        is Screen.JobScreen -> JobScreen(s.job, onBack = { screen = Screen.Home }) { screen = Screen.VideoScreen(s.job, it) }
        is Screen.VideoScreen -> VideoScreen(s.video) { screen = Screen.JobScreen(s.job) }
    }
}

private fun defaultLanguages(): String = when (val lang = Locale.getDefault().language) {
    "en" -> "en"
    else -> "$lang, en"
}

@Composable
private fun typeLabel(type: String) = stringResource(
    when (type) {
        "video" -> R.string.type_video
        "playlist" -> R.string.type_playlist
        "channel_videos" -> R.string.type_channel_videos
        "channel_playlists" -> R.string.type_channel_playlists
        else -> R.string.type_unknown
    }
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(sharedUrl: MutableState<String?>, open: (Job) -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val clipboard = LocalClipboardManager.current
    val run by Runner.state.collectAsStateWithLifecycle()
    var url by remember { mutableStateOf("") }
    var languages by remember { mutableStateOf(prefs.getString("languages", null) ?: defaultLanguages()) }
    var summaries by remember { mutableStateOf<List<JobSummary>>(emptyList()) }
    var showLog by remember { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    LaunchedEffect(sharedUrl.value) { sharedUrl.value?.let { url = it; sharedUrl.value = null } }
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    LaunchedEffect(run.running, run.done) {
        summaries = withContext(Dispatchers.IO) { Jobs.list(context).map(Jobs::summarise) }
    }
    val type = detectUrlType(url)

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    label = { Text(stringResource(R.string.url_label)) },
                    placeholder = { Text("https://www.youtube.com/…") },
                    singleLine = true,
                    supportingText = { if (url.isNotBlank()) Text(typeLabel(type)) },
                    isError = url.isNotBlank() && type == "unknown",
                    trailingIcon = {
                        IconButton(onClick = { clipboard.getText()?.text?.let { url = it.trim() } }) {
                            Icon(Icons.Default.ContentPaste, stringResource(R.string.paste))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                OutlinedTextField(
                    value = languages, onValueChange = { languages = it; prefs.edit().putString("languages", it).apply() },
                    label = { Text(stringResource(R.string.languages_label)) },
                    supportingText = { Text(stringResource(R.string.languages_hint)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                if (run.running) {
                    OutlinedButton(onClick = { Runner.stop(context) }, Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Stop, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.stop))
                    }
                } else {
                    Button(
                        onClick = { Runner.start(context, Jobs.create(context, url, languages)); showLog = true },
                        enabled = type != "unknown",
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Subtitles, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.get_transcripts))
                    }
                }
            }
            if (run.lines.isNotEmpty()) item { ProgressCard(run, showLog) { showLog = !showLog } }
            if (summaries.isNotEmpty()) item {
                Text(stringResource(R.string.library), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            } else if (!run.running) item {
                Text(stringResource(R.string.empty_library), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(summaries, key = { it.job.id }) { s ->
                ElevatedCard(Modifier.fillMaxWidth().clickable { open(s.job) }) {
                    Column(Modifier.padding(16.dp)) {
                        Text(s.title, style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${typeLabel(s.job.type)} · " + stringResource(R.string.counts, s.count, s.withTranscript),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (run.running && run.jobId == s.job.id) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(run: Runner.State, showLog: Boolean, toggle: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        run.running && run.total > 0 -> stringResource(R.string.progress, run.done, run.total)
                        run.running -> stringResource(R.string.working)
                        run.outcome == "cancelled" -> stringResource(R.string.stopped)
                        run.outcome == "error" -> stringResource(R.string.failed)
                        else -> stringResource(R.string.done)
                    },
                    style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = toggle) { Text(stringResource(if (showLog) R.string.hide_log else R.string.show_log)) }
            }
            if (run.running) {
                if (run.total > 0) LinearProgressIndicator(progress = { run.done / run.total.toFloat() }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (showLog) {
                val state = rememberLazyListState()
                LaunchedEffect(run.lines.size) { state.scrollToItem(maxOf(0, run.lines.size - 1)) }
                LazyColumn(state = state, modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(top = 8.dp)) {
                    items(run.lines) {
                        Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                    }
                }
            } else run.lines.lastOrNull()?.let {
                Text(it.trim(), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JobScreen(job: Job, onBack: () -> Unit, open: (Video) -> Unit) {
    val context = LocalContext.current
    val run by Runner.state.collectAsStateWithLifecycle()
    var videos by remember { mutableStateOf<List<Video>?>(null) }
    var query by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRefetch by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val saveCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        uri?.let { context.contentResolver.openOutputStream(it)?.use { out -> job.csv.inputStream().use { it.copyTo(out) } } }
    }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let { context.contentResolver.openOutputStream(it)?.use { out -> job.writeSrtZip(out) } }
    }
    LaunchedEffect(job.id, run.done, run.running) { videos = withContext(Dispatchers.IO) { job.videos() } }
    val title = remember(videos) { videos?.let { Jobs.summarise(job).title } ?: job.url }
    val busy = run.running && run.jobId == job.id
    val withSrt = videos.orEmpty().count { it.srt.isNotBlank() }
    val missingTimings = videos.orEmpty().count { it.transcript.isNotBlank() && it.srt.isBlank() }
    val zipName = "${safeName(title).ifEmpty { job.id }} SRT.zip"
    val shown = videos.orEmpty().filter {
        query.isBlank() || it.title.contains(query, true) || it.transcript.contains(query, true)
    }

    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.delete_title)) },
        text = { Text(stringResource(R.string.delete_body)) },
        confirmButton = { TextButton(onClick = { Jobs.delete(job); onBack() }) { Text(stringResource(R.string.delete)) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (confirmRefetch) AlertDialog(
        onDismissRequest = { confirmRefetch = false },
        title = { Text(stringResource(R.string.refetch_title)) },
        text = { Text(stringResource(R.string.refetch_body)) },
        confirmButton = {
            TextButton(onClick = {
                confirmRefetch = false
                val languages = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("languages", null) ?: job.languages
                job.csv.delete()
                Runner.start(context, Jobs.create(context, job.url, languages))
            }) { Text(stringResource(R.string.refetch)) }
        },
        dismissButton = { TextButton(onClick = { confirmRefetch = false }) { Text(stringResource(R.string.cancel)) } },
    )

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            actions = {
                IconButton(onClick = { Runner.start(context, job) }, enabled = !run.running) {
                    Icon(Icons.Default.Refresh, stringResource(R.string.update))
                }
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    val hasCsv = job.csv.exists()
                    MenuEntry(R.string.save_srt_zip, Icons.Default.FolderZip, withSrt > 0) { menu = false; saveZip.launch(zipName) }
                    MenuEntry(R.string.share_srt_zip, Icons.Default.Share, withSrt > 0) {
                        menu = false
                        shareFile(context, shareCopy(context, zipName) { job.writeSrtZip(it) }, "application/zip")
                    }
                    HorizontalDivider()
                    MenuEntry(R.string.export_csv, Icons.Default.SaveAlt, hasCsv) { menu = false; saveCsv.launch("transcripts-${job.id}.csv") }
                    MenuEntry(R.string.share_csv, Icons.Default.Share, hasCsv) { menu = false; shareFile(context, job.csv, "text/csv") }
                    HorizontalDivider()
                    MenuEntry(R.string.refetch, Icons.Default.Sync, !run.running) { menu = false; confirmRefetch = true }
                    MenuEntry(R.string.delete, Icons.Default.Delete, !busy) { menu = false; confirmDelete = true }
                }
            },
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    label = { Text(stringResource(R.string.search)) }, modifier = Modifier.fillMaxWidth(),
                )
            }
            if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (missingTimings > 0 && !busy) item {
                Card(Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.missing_timings, missingTimings), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
                }
            }
            items(shown) { v ->
                ListItem(
                    headlineContent = { Text(v.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.copy(textDirection = TextDirection.Content)) },
                    supportingContent = { Text(listOf(formatDate(v.uploadDate), formatDuration(v.duration)).filter { it.isNotEmpty() }.joinToString(" · ")) },
                    trailingContent = {
                        Icon(
                            if (v.transcript.isNotBlank()) Icons.Default.Subtitles else Icons.Default.SubtitlesOff,
                            stringResource(if (v.transcript.isNotBlank()) R.string.has_transcript else R.string.no_transcript),
                        )
                    },
                    modifier = Modifier.clickable { open(v) },
                )
            }
        }
    }
}

@Composable
private fun MenuEntry(label: Int, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label)) }, leadingIcon = { Icon(icon, null) }, enabled = enabled, onClick = onClick)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoScreen(video: Video, onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var timed by remember { mutableStateOf(prefs.getBoolean("timed", false)) }
    var showDescription by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val cues = remember(video) { video.cues() }
    val hasSrt = video.srt.isNotBlank()
    val rtlAware = LocalTextStyle.current.copy(textDirection = TextDirection.Content)
    val saveSrt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        uri?.let { context.contentResolver.openOutputStream(it)?.use { out -> out.write(video.srt.toByteArray()) } }
    }
    fun play(seconds: Long = 0) {
        val url = if (seconds > 0) "${video.url}&t=${seconds}s" else video.url
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(video.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
            actions = {
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(if (timed && hasSrt) video.srt else video.transcript)) },
                    enabled = video.transcript.isNotBlank(),
                ) { Icon(Icons.Default.ContentCopy, stringResource(if (timed && hasSrt) R.string.copy_srt else R.string.copy)) }
                IconButton(onClick = { play() }) { Icon(Icons.Default.PlayCircle, stringResource(R.string.open_youtube)) }
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    MenuEntry(R.string.share_text, Icons.Default.Share, video.transcript.isNotBlank()) {
                        menu = false
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, video.title)
                            .putExtra(Intent.EXTRA_TEXT, "${video.title}\n${video.url}\n\n${video.transcript}")
                        context.startActivity(Intent.createChooser(send, null))
                    }
                    MenuEntry(R.string.share_srt, Icons.Default.Subtitles, hasSrt) {
                        menu = false
                        shareFile(context, shareCopy(context, video.srtFileName) { it.write(video.srt.toByteArray()) }, "application/x-subrip")
                    }
                    MenuEntry(R.string.save_srt, Icons.Default.SaveAlt, hasSrt) { menu = false; saveSrt.launch(video.srtFileName) }
                }
            },
        )
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp)) {
            item {
                SelectionContainer { Text(video.title, style = MaterialTheme.typography.titleLarge.copy(textDirection = TextDirection.Content)) }
                Spacer(Modifier.height(4.dp))
                Text(
                    listOf(video.channel, formatDate(video.uploadDate), formatDuration(video.duration),
                        if (video.views > 0) stringResource(R.string.views, "%,d".format(video.views)) else "")
                        .filter { it.isNotEmpty() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (video.description.isNotBlank()) {
                    TextButton(onClick = { showDescription = !showDescription }, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(if (showDescription) R.string.hide_description else R.string.show_description))
                    }
                    if (showDescription) SelectionContainer { Text(video.description, style = MaterialTheme.typography.bodySmall.merge(rtlAware)) }
                }
                if (video.transcript.isNotBlank()) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                        listOf(false to R.string.text_view, true to R.string.timed_view).forEachIndexed { i, (value, label) ->
                            SegmentedButton(
                                selected = timed == value,
                                onClick = { timed = value; prefs.edit().putBoolean("timed", value).apply() },
                                shape = SegmentedButtonDefaults.itemShape(i, 2),
                            ) { Text(stringResource(label)) }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
            }
            when {
                video.transcript.isBlank() -> item {
                    Text(stringResource(R.string.no_transcript_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                !timed -> item {
                    SelectionContainer { Text(video.transcript, style = MaterialTheme.typography.bodyLarge.merge(rtlAware)) }
                }
                cues.isEmpty() -> item {
                    Text(stringResource(R.string.no_timings), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> items(cues) { cue ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            cue.label,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(72.dp).clickable { play(cue.start.toLong()) }.padding(top = 2.dp),
                        )
                        SelectionContainer(Modifier.weight(1f)) { Text(cue.text, style = MaterialTheme.typography.bodyLarge.merge(rtlAware)) }
                    }
                }
            }
        }
    }
}

/** Writes a file into the app's share folder so it can be handed to another app. */
private fun shareCopy(context: Context, name: String, write: (java.io.OutputStream) -> Unit): java.io.File {
    val dir = java.io.File(context.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
    return java.io.File(dir, name).also { f -> f.outputStream().use(write) }
}

private fun shareFile(context: Context, file: java.io.File, mime: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(null, uri)
    context.startActivity(Intent.createChooser(send, null))
}

private fun safeName(text: String) = text.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim(' ', '.').take(80)

private fun formatDate(yyyymmdd: String) =
    if (yyyymmdd.length == 8) "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6)}" else yyyymmdd

private fun formatDuration(seconds: Long): String = when {
    seconds <= 0 -> ""
    seconds >= 3600 -> "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
    else -> "%d:%02d".format(seconds / 60, seconds % 60)
}
