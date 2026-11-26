package com.example.vinylplayer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.WebView
import android.webkit.WebViewClient
import android.media.MediaMetadataRetriever
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL

private val Ink = Color(0xFF09090D)
private val Panel = Color(0xFF17151D)
private val Panel2 = Color(0xFF211B25)
private val Gold = Color(0xFFE6BC76)
private val Muted = Color(0xFFAAA3B1)
private val Wine = Color(0xFF4B182B)

data class Track(val uri: Uri, val title: String, val artist: String, val album: String)

fun coverFile(ctx: Context, t: Track) = File(ctx.filesDir, "cover_${(t.artist + "|" + t.album).hashCode()}.jpg")

private fun metadataTrack(ctx: Context, uri: Uri): Track {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(ctx, uri)
        Track(uri,
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: "Без названия",
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() } ?: "Неизвестный исполнитель",
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } ?: "Без альбома")
    } catch (_: Exception) {
        Track(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "Аудиофайл", "Неизвестный исполнитель", "Без альбома")
    } finally { runCatching { retriever.release() } }
}

fun loadTracks(ctx: Context): List<Track> {
    val list = mutableListOf<Track>()
    val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM)
    ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
        "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
        "${MediaStore.Audio.Media.ARTIST}, ${MediaStore.Audio.Media.ALBUM}")?.use { c ->
        while (c.moveToNext()) {
            val id = c.getLong(0)
            list += Track(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI.buildUpon().appendPath(id.toString()).build(),
                c.getString(1) ?: "Без названия", c.getString(2) ?: "Неизвестный исполнитель",
                c.getString(3) ?: "Без альбома")
        }
    }
    return list
}

private fun folderAudioFiles(ctx: Context, treeUri: Uri): List<Uri> {
    val found = mutableListOf<Uri>()
    fun walk(parentId: String) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE)
        ctx.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val mime = cursor.getString(1) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) walk(id)
                else if (mime.startsWith("audio/")) found += DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
            }
        }
    }
    runCatching { walk(DocumentsContract.getTreeDocumentId(treeUri)) }
    return found
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { VinylTheme { PlayerApp() } }
    }
}

@Composable
private fun VinylTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(primary = Gold, secondary = Color(0xFFC98A9E), background = Ink, surface = Panel)
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun PlayerApp() {
    val ctx = LocalContext.current
    val player = remember { ExoPlayer.Builder(ctx).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }
    val prefs = remember { ctx.getSharedPreferences("vinyl_library", Context.MODE_PRIVATE) }
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var current by remember { mutableStateOf<Track?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<Track?>(null) }
    var coverVersion by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var volume by remember { mutableFloatStateOf(1f) }
    var shuffle by remember { mutableStateOf(false) }
    var repeat by remember { mutableStateOf(false) }
    val rotation = remember { Animatable(0f) }

    LaunchedEffect(isPlaying) {
        while (isPlaying) rotation.animateTo(rotation.value + 360f, tween(2600, easing = LinearEasing))
    }
    LaunchedEffect(player, current) {
        while (true) {
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.takeIf { it > 0 } ?: 0L
            delay(500)
        }
    }
    LaunchedEffect(player) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
        })
    }

    fun saveImported(list: List<Track>) {
        val imported = (prefs.getStringSet("imported", emptySet()).orEmpty() + list.map { it.uri.toString() }).distinct()
        prefs.edit().putStringSet("imported", imported.toSet()).apply()
        tracks = (tracks + list).distinctBy { it.uri }
    }

    val multiPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val newTracks = uris.mapNotNull { uri ->
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching { metadataTrack(ctx, uri) }.getOrNull()
        }
        saveImported(newTracks)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val files = folderAudioFiles(ctx, uri)
            scopeImport(ctx, files) { saveImported(it) }
        }
    }

    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) tracks = runCatching { loadTracks(ctx) }.getOrDefault(emptyList())
    }
    LaunchedEffect(Unit) {
        tracks = runCatching { loadTracks(ctx) }.getOrDefault(emptyList())
        val stored = prefs.getStringSet("imported", emptySet()).orEmpty()
        val restored = stored.mapNotNull { s -> runCatching { metadataTrack(ctx, Uri.parse(s)) }.getOrNull() }
        tracks = (tracks + restored).distinctBy { it.uri }
        if (Build.VERSION.SDK_INT >= 23 && ctx.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(permission)
        }
    }

    val pickerTrack = picker
    if (pickerTrack != null) {
        BackHandler { picker = null }
        CoverPicker(pickerTrack) { imageUrl ->
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { URL(imageUrl).openStream().use { inp -> coverFile(ctx, pickerTrack).outputStream().use { inp.copyTo(it) } } }
                withContext(Dispatchers.Main) { coverVersion++; picker = null }
            }
        }
        return
    }

    val filtered = tracks.filter { "${it.title} ${it.artist} ${it.album}".contains(search, ignoreCase = true) }
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF24131E), Ink, Ink))).padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("VINYL PLAYER", color = Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Text("Твоя музыка.\nТвой ритм.", color = Color.White, fontSize = 25.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold)
            }
            Box(Modifier.size(46.dp).clip(CircleShape).background(Panel2), contentAlignment = Alignment.Center) {
                Text("♫", color = Gold, fontSize = 26.sp)
            }
        }
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = Panel.copy(alpha = .94))) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("NOW PLAYING", color = Muted, fontSize = 10.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                Box(Modifier.size(250.dp), contentAlignment = Alignment.Center) {
                    VinylDisc(Modifier.size(244.dp).graphicsLayer { rotationZ = rotation.value })
                    val track = current
                    if (track != null) {
                        val cover = coverFile(ctx, track)
                        key(coverVersion) {
                            AsyncImage(model = if (cover.exists()) cover else null, contentDescription = "Обложка альбома",
                                modifier = Modifier.size(82.dp).clip(CircleShape).background(Panel2))
                        }
                    } else {
                        Box(Modifier.size(82.dp).clip(CircleShape).background(Wine), contentAlignment = Alignment.Center) {
                            Text("VP", color = Gold, fontWeight = FontWeight.Black, fontSize = 24.sp)
                        }
                    }
                    Canvas(Modifier.size(250.dp)) {
                        drawLine(Gold.copy(alpha = .8f), start = androidx.compose.ui.geometry.Offset(size.width * .78f, size.height * .08f),
                            end = androidx.compose.ui.geometry.Offset(size.width * .62f, size.height * .43f), strokeWidth = 5.dp.toPx(), cap = StrokeCap.Round)
                        drawCircle(Color(0xFF8C6B46), radius = 8.dp.toPx(), center = androidx.compose.ui.geometry.Offset(size.width * .78f, size.height * .08f))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(current?.title ?: "Выбери пластинку", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(current?.let { "${it.artist}  •  ${it.album}" } ?: "Добавь музыку из своей библиотеки",
                    color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(14.dp))
                Slider(value = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    onValueChange = { if (duration > 0) player.seekTo((it * duration).toLong()) }, enabled = duration > 0,
                    colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold, inactiveTrackColor = Color(0xFF4A414C)))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(timeLabel(position), color = Muted, fontSize = 10.sp)
                    Text(timeLabel(duration), color = Muted, fontSize = 10.sp)
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Text(if (shuffle) "🔀" else "⇄", color = if (shuffle) Gold else Muted, modifier = Modifier.clickable { shuffle = !shuffle }.padding(12.dp), fontSize = 20.sp)
                    Text("|◀", color = Color.White, modifier = Modifier.clickable {
                        if (player.currentMediaItemIndex > 0) player.seekToPreviousMediaItem() else player.seekTo(0)
                    }.padding(12.dp), fontSize = 22.sp)
                    Box(Modifier.size(58.dp).shadow(8.dp, CircleShape).clip(CircleShape).background(Brush.linearGradient(listOf(Gold, Color(0xFFB8794C))))
                        .clickable { if (current != null) { if (player.isPlaying) player.pause() else player.play() } }, contentAlignment = Alignment.Center) {
                        Text(if (isPlaying) "Ⅱ" else "▶", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                    }
                    Text("▶|", color = Color.White, modifier = Modifier.clickable {
                        if (player.hasNextMediaItem()) player.seekToNextMediaItem()
                        else if (tracks.isNotEmpty()) playTrack(tracks, (tracks.indexOf(current).coerceAtLeast(0) + 1) % tracks.size, player) { current = it }
                    }.padding(12.dp), fontSize = 22.sp)
                    Text(if (repeat) "↻¹" else "↻", color = if (repeat) Gold else Muted, modifier = Modifier.clickable {
                        repeat = !repeat; player.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                    }.padding(12.dp), fontSize = 20.sp)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("🔉", fontSize = 14.sp)
                    Slider(value = volume, onValueChange = { volume = it; player.volume = it }, modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold, inactiveTrackColor = Color(0xFF4A414C)))
                    Text("🔊", fontSize = 14.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { picker = current }, enabled = current != null, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)) { Text("Обложка") }
                    Button(onClick = { multiPicker.launch(arrayOf("audio/*")) }, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Ink)) { Text("＋ Добавить", fontWeight = FontWeight.Bold) }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Моя библиотека", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text("${tracks.size} тр.", color = Muted, fontSize = 12.sp)
            Text("  Папка", color = Gold, fontSize = 12.sp, modifier = Modifier.clickable { folderPicker.launch(null) }.padding(start = 10.dp))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = search, onValueChange = { search = it }, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Поиск трека или исполнителя", color = Muted) }, singleLine = true,
            shape = RoundedCornerShape(16.dp), colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Gold, unfocusedBorderColor = Color(0xFF40323F),
                focusedTextColor = Color.White, unfocusedTextColor = Color.White, cursorColor = Gold))
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { it.uri.toString() }) { t ->
                val active = current?.uri == t.uri
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (active) Panel2 else Color.Transparent)
                    .clickable { playTrack(tracks, tracks.indexOf(t), player) { current = it } }.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).background(Wine), contentAlignment = Alignment.Center) {
                        val cover = coverFile(ctx, t)
                        if (cover.exists()) AsyncImage(model = cover, contentDescription = null, modifier = Modifier.fillMaxSize())
                        else Text("♫", color = Gold, fontSize = 21.sp)
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(t.title, color = if (active) Gold else Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.artist, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (active && isPlaying) Text("♫", color = Gold, fontSize = 20.sp)
                }
            }
            if (filtered.isEmpty()) item { Text("Музыки пока нет. Нажми «Добавить» или выбери папку.", color = Muted, modifier = Modifier.padding(16.dp), fontSize = 13.sp) }
        }
    }
}

private fun playTrack(list: List<Track>, index: Int, player: ExoPlayer, onSelected: (Track) -> Unit) {
    if (index !in list.indices) return
    val track = list[index]
    onSelected(track)
    player.setMediaItems(list.map { MediaItem.fromUri(it.uri) }, index, 0L)
    player.prepare()
    player.play()
}

private fun scopeImport(ctx: Context, uris: List<Uri>, onDone: (List<Track>) -> Unit) {
    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
        val result = uris.mapNotNull { runCatching { metadataTrack(ctx, it) }.getOrNull() }
        withContext(Dispatchers.Main) { onDone(result) }
    }
}

private fun timeLabel(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

@Composable
private fun VinylDisc(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val center = androidx.compose.ui.geometry.Offset(size.width / 2, size.height / 2)
        val radius = size.minDimension / 2
        drawCircle(Brush.radialGradient(listOf(Color(0xFF3D3941), Color(0xFF111116), Color(0xFF050507)), center, radius), radius, center)
        for (i in 1..13) {
            val r = radius * (0.28f + i * 0.052f)
            if (r < radius) drawCircle(Color.White.copy(alpha = if (i % 3 == 0) .11f else .045f), r, center, style = Stroke(width = 1.dp.toPx()))
        }
        drawCircle(Color(0xFF29232B), radius * .30f, center)
        drawCircle(Gold.copy(alpha = .65f), radius * .30f, center, style = Stroke(width = 1.dp.toPx()))
        drawCircle(Color(0xFF050507), radius * .025f, center)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CoverPicker(track: Track, onImageChosen: (String) -> Unit) {
    val url = remember(track) { Uri.Builder().scheme("https").authority("covers.musichoarders.xyz")
        .appendQueryParameter("artist", track.artist).appendQueryParameter("album", track.album)
        .appendQueryParameter("sources", "discogs,musicbrainz,applemusic,itunes,deezer,bandcamp").build().toString() }
    Column(Modifier.fillMaxSize().background(Ink)) {
        Text("Долгое нажатие на обложку — выбрать её", Modifier.padding(12.dp), color = Gold, style = MaterialTheme.typography.bodySmall)
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { c -> WebView(c).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; webViewClient = WebViewClient()
            setOnLongClickListener {
                val result = hitTestResult
                val image = result.type == WebView.HitTestResult.IMAGE_TYPE || result.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                if (image && result.extra != null) { onImageChosen(result.extra); true } else false
            }
            loadUrl(url)
        } })
    }
}
