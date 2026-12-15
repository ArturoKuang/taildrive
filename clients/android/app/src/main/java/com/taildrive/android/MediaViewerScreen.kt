package com.taildrive.android

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.DataInputStream
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val ViewerBackdrop = Color(0xFF0A0C10)
private val ViewerChrome = Color(0xCC11141B)
private val ViewerText = Color(0xFFF4F4F6)
private val ViewerMuted = Color(0xFFA1A8B3)

internal sealed interface ViewerSource {
    data object Loading : ViewerSource
    data class Error(val message: String) : ViewerSource
    data class ImageSource(val bitmap: Bitmap, val isThumbPlaceholder: Boolean) : ViewerSource
    data class StreamSource(val uri: Uri, val isLocal: Boolean) : ViewerSource
    data class LocalFileSource(val file: File) : ViewerSource
    data class TextSource(val text: String, val truncated: Boolean) : ViewerSource
    data object ExternalOnly : ViewerSource
}

@Composable
internal fun MediaViewerScreen(
    items: List<DriveItem>,
    initialPath: String,
    offlineIndex: OfflineIndex,
    pinningPaths: Set<String>,
    online: Boolean,
    onClose: () -> Unit,
    onLoadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
    onResolveStreamUri: suspend (DriveItem) -> Uri,
    onResolveLocalFile: suspend (DriveItem) -> File,
    onToggleOffline: (DriveItem) -> Unit,
    onOpenWith: (DriveItem) -> Unit,
    onOpenParentFolder: (DriveItem) -> Unit,
    obsidianTargetFor: (DriveItem) -> ObsidianVaultTarget?,
    onOpenInObsidian: (ObsidianVaultTarget) -> Unit,
    onDownload: (DriveItem) -> Unit,
    onShare: (DriveItem) -> Unit,
    onShowDetails: (DriveItem) -> Unit,
    onDelete: (DriveItem) -> Unit,
) {
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val initialIndex = remember(items, initialPath) {
        items.indexOfFirst { it.path == initialPath }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { items.size })
    val current = items[pagerState.currentPage.coerceIn(0, items.lastIndex)]
    val isPinned = offlineIndex.isPinned(current)
    val isPinning = current.path in pinningPaths
    val obsidianTarget = remember(current.path, isPinned) {
        if (isPinned) obsidianTargetFor(current) else null
    }
    var chromeVisible by remember { mutableStateOf(true) }
    var overflowOpen by remember { mutableStateOf(false) }

    BackHandler(onBack = onClose)

    Box(
        Modifier
            .fillMaxSize()
            .background(ViewerBackdrop),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            key = { index -> items[index].id },
        ) { page ->
            val item = items[page]
            val isCurrent = page == pagerState.currentPage
            ViewerPage(
                item = item,
                isCurrentPage = isCurrent,
                isPinned = offlineIndex.isPinned(item),
                online = online,
                onTapCanvas = { chromeVisible = !chromeVisible },
                onLoadThumbnail = onLoadThumbnail,
                onResolveStreamUri = onResolveStreamUri,
                onResolveLocalFile = onResolveLocalFile,
                onOpenWith = { onOpenWith(item) },
                onToggleOffline = { onToggleOffline(item) },
            )
        }

        if (chromeVisible) {
            Surface(
                color = ViewerChrome,
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(56.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close viewer", tint = ViewerText)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(
                            current.name,
                            color = ViewerText,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val countLabel = if (items.size > 1) {
                            "${pagerState.currentPage + 1} of ${items.size} · "
                        } else ""
                        val offlineLabel = if (isPinned) " · Offline" else ""
                        Text(
                            "$countLabel${formatSize(current.sizeBytes)}$offlineLabel",
                            color = ViewerMuted,
                            style = monospace,
                            maxLines = 1,
                        )
                    }
                    if (isPinned) {
                        IconButton(onClick = { onOpenWith(current) }) {
                            Icon(
                                painterResource(R.drawable.ic_open_in_new),
                                "Open locally",
                                tint = ViewerText,
                            )
                        }
                    }
                    IconButton(
                        enabled = !isPinning && (online || isPinned),
                        onClick = { onToggleOffline(current) },
                    ) {
                        if (isPinning) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = ViewerText,
                            )
                        } else {
                            Icon(
                                painterResource(R.drawable.ic_offline_pin),
                                if (isPinned) "Remove offline copy" else "Make available offline",
                                tint = if (isPinned) LocalDriveColors.current.online else ViewerText,
                            )
                        }
                    }
                    IconButton(enabled = online, onClick = { onShare(current) }) {
                        Icon(Icons.Default.Share, "Share link", tint = if (online) ViewerText else ViewerMuted)
                    }
                    Box {
                        IconButton(onClick = { overflowOpen = true }) {
                            Icon(Icons.Default.MoreVert, "More actions", tint = ViewerText)
                        }
                        DropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(if (isPinned) "Open locally…" else "Open with…") },
                                enabled = online || isPinned,
                                onClick = { overflowOpen = false; onOpenWith(current) },
                            )
                            if (obsidianTarget != null) {
                                DropdownMenuItem(
                                    text = { Text("Open in Obsidian") },
                                    onClick = { overflowOpen = false; onOpenInObsidian(obsidianTarget) },
                                )
                            }
                            if (isPinned) {
                                DropdownMenuItem(
                                    text = { Text("Open folder locally") },
                                    onClick = { overflowOpen = false; onOpenParentFolder(current) },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (isPinned) "Remove from offline" else "Make available offline") },
                                enabled = !isPinning && (online || isPinned),
                                onClick = { overflowOpen = false; onToggleOffline(current) },
                            )
                            DropdownMenuItem(
                                text = { Text("Save copy to device") },
                                enabled = online || isPinned,
                                onClick = { overflowOpen = false; onDownload(current) },
                            )
                            DropdownMenuItem(
                                text = { Text("File details") },
                                onClick = { overflowOpen = false; onShowDetails(current) },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                enabled = online,
                                onClick = { overflowOpen = false; onDelete(current) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewerPage(
    item: DriveItem,
    isCurrentPage: Boolean,
    isPinned: Boolean,
    online: Boolean,
    onTapCanvas: () -> Unit,
    onLoadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
    onResolveStreamUri: suspend (DriveItem) -> Uri,
    onResolveLocalFile: suspend (DriveItem) -> File,
    onOpenWith: () -> Unit,
    onToggleOffline: () -> Unit,
) {
    val kind = remember(item) { item.mediaKind() }
    var source by remember(item.path, item.sha256, online, isPinned) {
        mutableStateOf<ViewerSource>(ViewerSource.Loading)
    }

    LaunchedEffect(item.path, item.sha256, online, isPinned) {
        if (item.sizeBytes == 0L) {
            source = ViewerSource.Error("This file is empty.")
            return@LaunchedEffect
        }
        if (!online && !isPinned) {
            source = ViewerSource.Error("Connect to TailDrive to view this online-only file.")
            return@LaunchedEffect
        }
        when (kind) {
            MediaKind.Image -> {
                val quickThumb = onLoadThumbnail(item, 256)
                if (quickThumb != null) {
                    source = ViewerSource.ImageSource(quickThumb, isThumbPlaceholder = true)
                }
                val highRes = onLoadThumbnail(item, 1600)
                source = when {
                    highRes != null -> ViewerSource.ImageSource(highRes, isThumbPlaceholder = false)
                    quickThumb != null -> ViewerSource.ImageSource(quickThumb, isThumbPlaceholder = false)
                    else -> ViewerSource.Error("Could not decode image preview.")
                }
            }
            MediaKind.Video, MediaKind.Audio -> {
                source = ViewerSource.Loading
                runCatching { onResolveStreamUri(item) }
                    .onSuccess { uri -> source = ViewerSource.StreamSource(uri, uri.scheme == "file") }
                    .onFailure { err -> source = ViewerSource.Error(err.message ?: "Unable to stream media.") }
            }
            MediaKind.Pdf -> {
                source = ViewerSource.Loading
                runCatching { onResolveLocalFile(item) }
                    .onSuccess { file -> source = ViewerSource.LocalFileSource(file) }
                    .onFailure { err -> source = ViewerSource.Error(err.message ?: "Unable to load PDF.") }
            }
            MediaKind.Text -> {
                source = ViewerSource.Loading
                runCatching {
                    val file = onResolveLocalFile(item)
                    withContext(Dispatchers.IO) {
                        val maxBytes = 512L * 1024
                        val truncated = file.length() > maxBytes
                        val count = minOf(file.length(), maxBytes).toInt()
                        val bytes = ByteArray(count)
                        file.inputStream().use { DataInputStream(it).readFully(bytes) }
                        ViewerSource.TextSource(bytes.decodeToString(), truncated)
                    }
                }.onSuccess { source = it }
                    .onFailure { err -> source = ViewerSource.Error(err.message ?: "Unable to read text file.") }
            }
            MediaKind.Other -> {
                source = ViewerSource.ExternalOnly
            }
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (val current = source) {
            ViewerSource.Loading -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = ViewerText)
                    Text("Loading ${item.name}…", color = ViewerMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            is ViewerSource.Error -> {
                Column(
                    Modifier.padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(current.message, color = ViewerMuted, textAlign = TextAlign.Center)
                    if (online || isPinned) {
                        Button(onClick = onOpenWith) { Text("Open with…") }
                    }
                }
            }
            is ViewerSource.ImageSource -> {
                ZoomableImageView(
                    bitmap = current.bitmap,
                    description = item.name,
                    loadingHighRes = current.isThumbPlaceholder,
                    onTap = onTapCanvas,
                )
            }
            is ViewerSource.StreamSource -> {
                if (kind == MediaKind.Video) {
                    VideoStreamPlayer(
                        uri = current.uri,
                        isCurrentPage = isCurrentPage,
                        onError = { msg -> source = ViewerSource.Error(msg) },
                    )
                } else {
                    AudioStreamPlayer(
                        name = item.name,
                        uri = current.uri,
                        isCurrentPage = isCurrentPage,
                        onError = { msg -> source = ViewerSource.Error(msg) },
                    )
                }
            }
            is ViewerSource.LocalFileSource -> {
                MultiPagePdfViewer(file = current.file, onTap = onTapCanvas)
            }
            is ViewerSource.TextSource -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(top = 56.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        SelectionContainer {
                            Text(current.text, style = monospace, color = ViewerText)
                        }
                    }
                    if (current.truncated) {
                        Surface(color = ViewerChrome, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "Showing first 512 KiB — use Open with… or Save copy for the complete file.",
                                color = ViewerMuted,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
            ViewerSource.ExternalOnly -> {
                Column(
                    Modifier
                        .padding(32.dp)
                        .pointerInput(Unit) { detectTapGestures(onTap = { onTapCanvas() }) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_file),
                        null,
                        Modifier.size(52.dp),
                        tint = ViewerMuted,
                    )
                    Text(
                        item.name,
                        color = ViewerText,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "${formatSize(item.sizeBytes)} · ${item.mime ?: "File"}",
                        color = ViewerMuted,
                        style = monospace,
                    )
                    Spacer(Modifier.height(4.dp))
                    Button(onClick = onOpenWith) {
                        Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open with…")
                    }
                    if (!isPinned && online) {
                        androidx.compose.material3.TextButton(onClick = onToggleOffline) {
                            Text("Make available offline", color = ViewerText)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableImageView(
    bitmap: Bitmap,
    description: String,
    loadingHighRes: Boolean,
    onTap: () -> Unit,
) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        if (pointerCount >= 2 || scale > 1.01f) {
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            if (nextScale <= 1.01f) {
                                offset = Offset.Zero
                            } else {
                                val maxX = size.width * (nextScale - 1f) / 2f
                                val maxY = size.height * (nextScale - 1f) / 2f
                                offset = Offset(
                                    (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    (offset.y + panChange.y).coerceIn(-maxY, maxY),
                                )
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = description,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y,
                ),
        )
        if (loadingHighRes) {
            Surface(
                color = ViewerChrome,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 20.dp),
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = ViewerText)
                    Text("Loading full quality…", color = ViewerText, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun VideoStreamPlayer(
    uri: Uri,
    isCurrentPage: Boolean,
    onError: (String) -> Unit,
) {
    var buffering by remember(uri) { mutableStateOf(true) }
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }

    LaunchedEffect(isCurrentPage, videoViewRef) {
        val view = videoViewRef ?: return@LaunchedEffect
        if (isCurrentPage) {
            if (!view.isPlaying) runCatching { view.start() }
        } else {
            if (view.isPlaying) runCatching { view.pause() }
        }
    }

    DisposableEffect(uri) {
        onDispose {
            runCatching { videoViewRef?.stopPlayback() }
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 56.dp),
            factory = { ctx ->
                VideoView(ctx).apply {
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                    setOnPreparedListener { mp ->
                        buffering = false
                        mp.isLooping = false
                        if (isCurrentPage) start()
                    }
                    setOnErrorListener { _, _, _ ->
                        buffering = false
                        onError("This video codec cannot be played inline. Use Open with… to launch a video player.")
                        true
                    }
                    setVideoURI(uri)
                    videoViewRef = this
                }
            },
            update = { view ->
                videoViewRef = view
            },
        )
        if (buffering) {
            CircularProgressIndicator(color = ViewerText)
        }
    }
}

@Composable
private fun AudioStreamPlayer(
    name: String,
    uri: Uri,
    isCurrentPage: Boolean,
    onError: (String) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var prepared by remember(uri) { mutableStateOf(false) }
    var playing by remember(uri) { mutableStateOf(false) }
    var durationMs by remember(uri) { mutableIntStateOf(0) }
    var positionMs by remember(uri) { mutableIntStateOf(0) }
    val player = remember(uri) { MediaPlayer() }

    DisposableEffect(uri) {
        runCatching {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            player.setDataSource(context, uri)
            player.setOnPreparedListener { mp ->
                prepared = true
                durationMs = mp.duration.coerceAtLeast(0)
                if (isCurrentPage) {
                    mp.start()
                    playing = true
                }
            }
            player.setOnCompletionListener {
                playing = false
                positionMs = durationMs
            }
            player.setOnErrorListener { _, _, _ ->
                onError("Unable to play this audio file inline. Use Open with…")
                true
            }
            player.prepareAsync()
        }.onFailure { err ->
            onError(err.message ?: "Unable to play audio.")
        }
        onDispose {
            runCatching {
                if (player.isPlaying) player.stop()
                player.release()
            }
        }
    }

    LaunchedEffect(isCurrentPage, prepared) {
        if (!prepared) return@LaunchedEffect
        if (!isCurrentPage && playing) {
            runCatching { player.pause() }
            playing = false
        }
    }

    LaunchedEffect(playing, prepared) {
        while (playing && prepared) {
            positionMs = runCatching { player.currentPosition }.getOrDefault(positionMs)
            delay(250)
        }
    }

    Surface(
        color = ViewerChrome,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.padding(24.dp).fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
                shape = CircleShape,
                modifier = Modifier.size(64.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(R.drawable.ic_audio),
                        null,
                        Modifier.size(32.dp),
                        tint = ViewerText,
                    )
                }
            }
            Text(name, color = ViewerText, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (!prepared) {
                CircularProgressIndicator(Modifier.size(24.dp), color = ViewerText)
            } else {
                Slider(
                    value = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                    onValueChange = { fraction ->
                        val target = (fraction * durationMs).toInt()
                        positionMs = target
                        runCatching { player.seekTo(target) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatDurationMs(positionMs), color = ViewerMuted, style = monospace)
                    Text(formatDurationMs(durationMs), color = ViewerMuted, style = monospace)
                }
                IconButton(
                    onClick = {
                        if (playing) {
                            runCatching { player.pause() }
                            playing = false
                        } else {
                            runCatching { player.start() }
                            playing = true
                        }
                    },
                    modifier = Modifier
                        .size(56.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                ) {
                    if (playing) {
                        Icon(painterResource(R.drawable.ic_pause), "Pause", tint = Color.White)
                    } else {
                        Icon(Icons.Default.PlayArrow, "Play", tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiPagePdfViewer(file: File, onTap: () -> Unit) {
    val holder = remember(file.absolutePath) {
        runCatching {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(fd)
            fd to renderer
        }.getOrNull()
    }

    DisposableEffect(holder) {
        onDispose {
            holder?.let { (fd, renderer) ->
                runCatching { renderer.close() }
                runCatching { fd.close() }
            }
        }
    }

    if (holder == null) {
        Text("Could not open PDF.", color = ViewerMuted)
        return
    }
    val renderer = holder.second
    val pageCount = renderer.pageCount
    val renderLock = remember(renderer) { Any() }

    Box(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(top = 56.dp)
            .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(pageCount) { pageIndex ->
                val pageBitmap by produceState<Bitmap?>(initialValue = null, key1 = file.absolutePath, key2 = pageIndex) {
                    value = withContext(Dispatchers.IO) {
                        synchronized(renderLock) {
                            runCatching {
                                renderer.openPage(pageIndex).use { page ->
                                    val targetW = 1280
                                    val scale = targetW.toFloat() / page.width.coerceAtLeast(1)
                                    val h = (page.height * scale).toInt().coerceIn(1, 3200)
                                    val bmp = Bitmap.createBitmap(targetW, h, Bitmap.Config.ARGB_8888)
                                    bmp.eraseColor(android.graphics.Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    bmp
                                }
                            }.getOrNull()
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (pageBitmap != null) {
                        Image(
                            bitmap = pageBitmap!!.asImageBitmap(),
                            contentDescription = "Page ${pageIndex + 1} of $pageCount",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.White, RoundedCornerShape(4.dp)),
                        )
                    } else {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(360.dp)
                                .background(ViewerChrome, RoundedCornerShape(4.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = ViewerText, strokeWidth = 2.dp)
                        }
                    }
                    Text(
                        "Page ${pageIndex + 1} of $pageCount",
                        color = ViewerMuted,
                        style = monospace,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

private fun formatDurationMs(ms: Int): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val mins = totalSeconds / 60
    val secs = totalSeconds % 60
    return String.format(Locale.getDefault(), "%d:%02d", mins, secs)
}
