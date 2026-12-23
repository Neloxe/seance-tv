@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.seance.ui

import android.app.Activity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import tv.seance.Layer
import tv.seance.SeanceApp
import tv.seance.core.Failure
import tv.seance.core.MediaType
import tv.seance.core.PlayInfo
import tv.seance.core.PlayTarget
import tv.seance.core.RawTrack
import tv.seance.core.SeanceError
import tv.seance.core.SourceClient
import tv.seance.core.Wish
import tv.seance.core.lack
import tv.seance.core.missingText
import tv.seance.core.nameTracks
import tv.seance.core.presume
import tv.seance.core.trackLanguage
import tv.seance.core.wishFor
import tv.seance.message

private const val HIDE_AFTER = 4500L
private const val SAVE_EVERY = 10_000L
/** Le temps que le fournisseur oublie la connexion précédente. */
private const val RETRY_DELAY = 2500L
/** Au-delà, une autre source ne changera rien. */
private const val RELAYS = 3
private const val WATCHED = 0.93
/** Fichiers ouverts pour rien, et temps passé, avant de se contenter d'une autre langue. */
private const val MISSES = 4
private const val SEARCH_FOR = 15_000L
/** Le temps de lire l'avertissement sans gêner le film. */
private const val NOTE_FOR = 9000L

private fun build(app: SeanceApp, context: android.content.Context): ExoPlayer {
    val http = app.http.newBuilder().cache(null).protocols(listOf(okhttp3.Protocol.HTTP_1_1)).dns(tv.seance.core.Ipv4First).readTimeout(20, TimeUnit.SECONDS).build()
    val source = OkHttpDataSource.Factory(http).setUserAgent(SourceClient.USER_AGENT)
    // Le décodeur de la télé d'abord ; ffmpeg prend le relais pour les sons qu'elle ne connaît pas (AC3, DTS…).
    val renderers = DefaultRenderersFactory(context).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON).setEnableDecoderFallback(true)
    // Une clé HDMI a peu de mémoire : on borne l'avance en octets, un film 4K la saturerait.
    val load = DefaultLoadControl.Builder().setBufferDurationsMs(20_000, 60_000, 1500, 4000).setTargetBufferBytes(80 shl 20).setPrioritizeTimeOverSizeThresholds(false).build()
    return ExoPlayer.Builder(context, renderers).setMediaSourceFactory(DefaultMediaSourceFactory(source).setLoadErrorHandlingPolicy(Refusals)).setLoadControl(load)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true).build()
}

/** Pistes de départ : la langue voulue, sinon la plus proche. Des sous-titres d'office si l'on n'entend pas la langue qu'on lit. */
private fun ExoPlayer.prefer(wish: Wish, heard: Boolean) {
    val read = if (wish.subtitled) "fr" else wish.target
    // Une version originale en français se passe de sous-titres.
    val subtitles = !heard || wish.subtitled && wish.target != "fr"
    trackSelectionParameters = trackSelectionParameters.buildUpon().run {
        setPreferredAudioLanguages(*(listOf(wish.target, wish.original) + if (wish.target == null) listOf("en", "ja", "ko", "es", "it", "de") else listOf("en")).filterNotNull().distinct().toTypedArray())
        setPreferredTextLanguages(*(if (subtitles) listOfNotNull(read, "fr").distinct() else emptyList()).toTypedArray())
        // Sinon, sous-titres seulement si l'on choisit d'en mettre, ou s'ils sont forcés (passages en langue étrangère).
        setIgnoredTextSelectionFlags(if (subtitles) 0 else C.SELECTION_FLAG_DEFAULT)
        build()
    }
}

/** Pistes audio que la télé sait lire, avec leur langue ; null quand ni le fichier ni la source ne la disent. */
private class Sound(val group: Tracks.Group, val index: Int, val language: String?)
private fun sounds(tracks: Tracks, implied: String?): List<Sound> {
    val list = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it, true) }.map { group to it } }
    val languages = presume(list.map { (group, i) -> group.getTrackFormat(i).let { trackLanguage(it.language, it.label) } }, implied)
    return list.zip(languages) { (group, i), language -> Sound(group, i, language) }
}
private fun chosen(tracks: Tracks, type: Int): Format? = tracks.groups.filter { it.type == type }.firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }

private class Track(val label: String, val detail: String, val chosen: Boolean, val override: TrackSelectionOverride)

private fun codecOf(format: Format): String? = when (format.sampleMimeType) {
    MimeTypes.AUDIO_AC3 -> "Dolby Digital"
    MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus"
    MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
    MimeTypes.AUDIO_DTS -> "DTS"
    MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "DTS-HD"
    MimeTypes.AUDIO_AAC -> "AAC"
    else -> null
}

private fun choices(tracks: Tracks, type: Int): List<Track> {
    val found = tracks.groups.filter { it.type == type }.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it, true) }.map { group to it } }
    val names = nameTracks(found.map { (group, i) ->
        val f = group.getTrackFormat(i)
        fun role(flag: Int) = f.roleFlags and flag != 0
        RawTrack(
            f.language, f.label, if (type == C.TRACK_TYPE_AUDIO) f.channelCount.coerceAtLeast(0) else 0, codecOf(f), f.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
            role(C.ROLE_FLAG_CAPTION) || role(C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND), role(C.ROLE_FLAG_DESCRIBES_VIDEO), role(C.ROLE_FLAG_COMMENTARY)
        )
    })
    return found.zip(names) { (group, i), name -> Track(name.name, name.detail.replaceFirstChar { it.uppercase() }, group.isTrackSelected(i), TrackSelectionOverride(group.mediaTrackGroup, i)) }
}

@Composable
fun PlayerScreen(layer: Layer.Play) {
    val app = LocalApp.current
    val state = app.state
    val context = LocalContext.current
    val memory = LocalMemory.current
    val player = remember { build(app, context) }
    var target by remember { mutableStateOf(layer.target) }
    var version by remember { mutableStateOf(layer.version) }
    var info by remember { mutableStateOf<PlayInfo?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<SeanceError?>(null) }
    /** Version qui vient de casser, et comment : la suivante prend le relais au même endroit. */
    var broken by remember { mutableStateOf<Pair<String, Failure>?>(null) }
    var relays by remember { mutableIntStateOf(0) }
    var force by remember { mutableStateOf(false) }
    /** Recherche de la langue voulue : fichiers ouverts pour rien, et depuis quand. */
    var misses by remember { mutableIntStateOf(0) }
    var since by remember { mutableLongStateOf(0) }
    var searched by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(emptyList<String>()) }
    /** Une langue choisie dans le volet vaut pour les épisodes suivants. */
    var own by remember { mutableStateOf(false) }
    var resumeAt by remember { mutableLongStateOf(0) }
    var rendered by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0) }
    var duration by remember { mutableLongStateOf(0) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var ratio by remember { mutableStateOf(16 / 9f) }
    var cues by remember { mutableStateOf<CueGroup>(CueGroup.EMPTY_TIME_ZERO) }
    // Barre visible jusqu'à cet instant ; le volet des langues la retient.
    var shown by remember { mutableStateOf(false) }
    var touched by remember { mutableLongStateOf(0) }
    var panel by remember { mutableStateOf(false) }
    /** Avance en cours de réglage : on ne saute qu'une fois le doigt levé, pour ne pas relancer le flux à chaque appui. */
    var seeking by remember { mutableStateOf<Long?>(null) }
    val surface = remember { FocusRequester() }
    val bar = remember { FocusRequester() }
    val nextButton = remember { Memory() }

    fun save() {
        val current = info ?: return
        val at = player.currentPosition / 1000.0
        val total = player.duration.takeIf { it != C.TIME_UNSET }?.div(1000.0) ?: return
        app.scope.launch0 { app.library.shelf.read { saveProgress(current.target, current.version, at, total, current.picked) } }
    }
    fun wake() {
        shown = true
        touched = System.currentTimeMillis()
    }
    fun go(next: PlayTarget) {
        save()
        player.stop()
        info = null
        rendered = false
        ended = false
        shown = false
        relays = 0
        misses = 0
        searched = false
        notes = emptyList()
        resumeAt = 0
        target = next
    }

    DisposableEffect(Unit) {
        val window = (context as Activity).window
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        app.library.playing.value = true
        val session = MediaSession.Builder(context, player).build()
        var retries = 0
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                if (isPlaying) retries = 0
            }
            override fun onRenderedFirstFrame() { rendered = true }
            override fun onTracksChanged(all: Tracks) {
                tracks = all
                val current = info?.takeIf { !searched && all.groups.isNotEmpty() } ?: return
                searched = true
                val sounds = sounds(all, current.implied)
                val found = sounds.map { it.language }
                val now = System.currentTimeMillis()
                if (misses == 0) since = now
                val stop = misses >= MISSES - 1 || now - since > SEARCH_FOR
                if (app.library.listen(current, found, stop) && !own) {
                    misses = if (stop) MISSES else misses + 1
                    player.stop()
                    attempt++
                    return
                }
                val sizes = all.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { g -> (0 until g.length).map(g::getTrackFormat) }
                // Un flux adaptatif propose plusieurs tailles : la plus grande compte.
                val warning = app.library.look(current, sizes.maxOfOrNull { it.width } ?: 0, sizes.maxOfOrNull { it.height } ?: 0)
                notes = listOfNotNull(warning?.label)
                if (own) return
                val wish = current.wish ?: wishFor(app.settings.audio, null)
                val missing = lack(found, wish)
                val selected = sounds.firstOrNull { it.group.isTrackSelected(it.index) }
                // Une piste sans étiquette échappe au choix du lecteur : on la désigne.
                val better = if (wish.target == null) null else if (missing == 0) sounds.firstOrNull { it.language == wish.target } else sounds.firstOrNull { it.language == null }
                if (better != null && better.language != selected?.language)
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(better.group.mediaTrackGroup, better.index)).build()
                if (missing == 0) return
                val heard = (better ?: selected)?.language
                // Le son n'est pas celui qu'on voulait : les sous-titres aident, puis l'avertissement les annonce.
                if (heard != null) player.prefer(wish, false)
                // Une version choisie à la main n'est pas une surprise.
                if (current.wish != null) notes = listOfNotNull(warning?.label, missingText(wish.choice, heard))
            }
            override fun onCues(group: CueGroup) { cues = group }
            override fun onVideoSizeChanged(size: VideoSize) { if (size.height > 0) ratio = size.width * size.pixelWidthHeightRatio / size.height }
            override fun onPlaybackStateChanged(now: Int) {
                if (now == Player.STATE_ENDED) {
                    save()
                    ended = true
                }
            }
            override fun onPlayerError(failure: PlaybackException) {
                val at = player.currentPosition
                val code = httpCode(failure)
                val spares = relays < RELAYS && (info?.spares ?: 0) > 0
                // Coupure ou connexion précédente encore ouverte : on réessaie au même endroit avant de déranger.
                // Tant que rien n'est à l'écran, une autre source répond plus vite.
                if (retries++ < (if (!spares) 2 else if (rendered) 1 else 0) && failure.errorCode in 2000..2999 && code != 404) {
                    app.scope.launch0 {
                        delay(RETRY_DELAY)
                        if (player.playerError != null) {
                            player.seekTo(at)
                            player.prepare()
                        }
                    }
                } else {
                    save()
                    val current = version ?: return
                    app.scope.launch0 {
                        val why = when {
                            code == 401 || code == 403 || code == 429 || code == 458 -> app.library.refusal(current)
                            code == 404 -> SeanceError(Failure.STREAM_MISSING)
                            failure.errorCode in 2000..2999 -> SeanceError(Failure.SOURCE_UNREACHABLE)
                            failure.errorCode in 3000..4999 -> SeanceError(Failure.STREAM_FAILED)
                            else -> SeanceError(Failure.UNKNOWN)
                        }
                        if (spares) {
                            relays++
                            if (at > 0) resumeAt = at
                            broken = current to why.failure
                            attempt++
                        } else error = why
                    }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            save()
            player.removeListener(listener)
            session.release()
            player.release()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            app.library.playing.value = false
            app.library.released()
            state.touch()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        player.pause()
        save()
    }

    LaunchedEffect(target, attempt) {
        error = null
        try {
            val failed = broken
            val found = app.library.play(target, layer.version, app.settings.audio, failed, force, misses >= MISSES)
            if (rendered && failed != null && found.version != failed.first) state.say("Une autre source a pris le relais")
            broken = null
            force = false
            info = found
            version = found.version
            searched = false
            notes = emptyList()
            if (!own) player.prefer(found.wish ?: wishFor(app.settings.audio, null), true)
            val item = MediaItem.Builder().setUri(found.url).setMediaMetadata(MediaMetadata.Builder().setTitle(found.title).setSubtitle(found.label).build()).build()
            player.setMediaItem(item, if (resumeAt > 0) resumeAt else (found.start * 1000).toLong())
            player.playWhenReady = true
            player.prepare()
        } catch (failure: SeanceError) {
            broken = null
            force = false
            error = failure
        }
    }
    LaunchedEffect(Unit) {
        var saved = System.currentTimeMillis()
        while (isActive) {
            position = player.currentPosition
            duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
            if (player.isPlaying && System.currentTimeMillis() - saved > SAVE_EVERY) {
                saved = System.currentTimeMillis()
                save()
            }
            delay(250)
        }
    }
    LaunchedEffect(shown, touched, panel, playing) {
        // En pause, la barre reste : on sait où l'on en est.
        if (shown && !panel && playing) {
            delay(HIDE_AFTER)
            shown = false
        }
    }
    LaunchedEffect(notes, rendered) {
        if (notes.isEmpty() || !rendered) return@LaunchedEffect
        delay(NOTE_FOR)
        notes = emptyList()
    }
    LaunchedEffect(seeking) {
        val to = seeking ?: return@LaunchedEffect
        delay(550)
        player.seekTo(to)
        position = to
        seeking = null
    }
    // Barre fermée, les touches vont à l'image ; ouverte, à la barre.
    LaunchedEffect(shown, rendered, error, ended) { if (error == null && !ended) runCatching { (if (shown) bar else surface).requestFocus() } }

    fun seek(direction: Int, repeats: Int) {
        if (duration <= 0) return
        // Touche tenue : de plus en plus vite, un film de deux heures se parcourt en quelques secondes.
        val step = if (repeats < 6) 10_000L else if (repeats < 16) 30_000L else 90_000L
        seeking = ((seeking ?: position) + direction * step).coerceIn(0, duration - 1000)
        wake()
    }
    fun toggle() {
        if (player.isPlaying) player.pause() else player.play()
        wake()
    }

    BackHandler(shown && !panel && error == null && !ended && playing) { shown = false }
    Box(
        Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { event ->
            val native = event.nativeKeyEvent
            if (error != null || ended || info == null) return@onPreviewKeyEvent false
            val down = native.action == KeyEvent.ACTION_DOWN
            if (down) touched = System.currentTimeMillis()
            when (native.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_SPACE -> { if (down && native.repeatCount == 0) toggle(); true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) seek(1, native.repeatCount + 6); true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) seek(-1, native.repeatCount + 6); true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) info?.next?.let { go(target.copy(season = it.season, episode = it.episode)) }; true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { if (down) state.pop(); true }
                KeyEvent.KEYCODE_CAPTIONS -> { if (down) panel = true; true }
                else -> false
            }
        }
    ) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            AndroidView({ SurfaceView(it).also(player::setVideoSurfaceView) }, Modifier.aspectRatio(ratio, ratio < 16 / 9f))
        }
        AndroidView({
            SubtitleView(it).apply {
                setStyle(CaptionStyleCompat(android.graphics.Color.WHITE, android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, null))
                setApplyEmbeddedStyles(true)
            }
        }, Modifier.fillMaxSize().padding(bottom = if (shown) 160.dp else 0.dp)) { it.setCues(cues.cues) }
        if (!rendered && error == null) {
            // Ce qui se prépare s'affiche tout de suite, avec l'amorce du logo.
            Box(Modifier.fillMaxSize().background(Night), Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Hall(130.dp, scene = Scenes.leader)
                    T(info?.title ?: "", Type.title, Modifier.padding(top = 18.dp), lines = 1)
                    T(info?.label ?: "", color = Muted, lines = 1)
                }
            }
        }
        // Barre fermée : gauche et droite avancent, OK met en pause, haut et bas ouvrent la barre.
        if (error == null && !ended) Box(
            Modifier.fillMaxSize().focusRequester(surface).onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.action != KeyEvent.ACTION_DOWN || info == null) return@onPreviewKeyEvent false
                when (native.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (native.repeatCount == 0) toggle(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { seek(-1, native.repeatCount); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { seek(1, native.repeatCount); true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { wake(); true }
                    else -> false
                }
            }.focusableQuiet()
        )
        val current = info
        AnimatedVisibility(shown && rendered && error == null && !ended, Modifier.align(Alignment.BottomCenter), fadeIn(), fadeOut()) {
            if (current != null) Controls(
                current, seeking ?: position, duration, player.bufferedPosition, playing, bar,
                onSeek = ::seek, onToggle = ::toggle, onTracks = { panel = true },
                onRestart = { player.seekTo(0); player.play(); wake() },
                onNext = current.next?.let { next -> { go(target.copy(season = next.season, episode = next.episode)) } }
            )
        }
        AnimatedVisibility(notes.isNotEmpty() && rendered && error == null && !ended && !panel, Modifier.align(Alignment.TopEnd), fadeIn(), fadeOut()) {
            val lines = remember { notes }
            // Pas de cadre : un voile dans le coin suffit à lire sur une image claire.
            Column(
                Modifier.drawBehind {
                    scale(1f, size.height / size.width, Offset(size.width, 0f)) {
                        drawRect(Brush.radialGradient(0f to Color.Black.copy(alpha = 0.72f), 0.45f to Color.Black.copy(alpha = 0.45f), 1f to Color.Transparent, center = Offset(size.width, 0f), radius = size.width), size = Size(size.width, size.width))
                    }
                }.padding(120.dp, EdgeY, Edge, 60.dp),
                Arrangement.spacedBy(6.dp), Alignment.End
            ) {
                // La langue manquante tient sur deux lignes : les sous-titres s'y ajoutent.
                val subtitled = chosen(tracks, C.TRACK_TYPE_TEXT) != null
                for (line in lines) StateMark(Mark(if (subtitled && '\n' in line) line.removeSuffix(".") + ", avec des sous-titres." else line, true), Modifier.widthIn(max = 440.dp), lines = 4, style = Type.strong.copy(shadow = Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, 2f), 8f)))
            }
        }
        if (panel) {
            CompositionLocalProvider(LocalMemory provides remember { Memory() }) {
                TrackPanel(tracks, player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT), { override ->
                    own = true
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(override.type, false).setOverrideForType(override).apply {
                        // L'épisode suivant garde cette langue.
                        val chosen = override.mediaTrackGroup.getFormat(override.trackIndices.first()).language
                        if (chosen != null) if (override.type == C.TRACK_TYPE_AUDIO) setPreferredAudioLanguage(chosen) else setPreferredTextLanguage(chosen)
                    }.build()
                }, { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build() }) {
                    panel = false
                    wake()
                    runCatching { bar.requestFocus() }
                }
            }
        }
        if (ended && error == null) CompositionLocalProvider(LocalMemory provides nextButton) {
            val next = current?.next
            if (next != null) NextEpisode(next, app.settings.chain, { go(target.copy(season = next.season, episode = next.episode)) }) { state.pop() }
            else LaunchedEffect(Unit) { state.pop() }
        }
        error?.let { failure ->
            memory.waiting = true
            Box(Modifier.fillMaxSize().background(Night)) { 
                val full = failure.failure == Failure.STREAM_LIMIT
                Message(Scenes.broken, if (full) "Toutes les places sont prises" else "La séance est interrompue", message(failure), if (full) "Lire quand même" else "Réessayer") {
                    force = full
                    relays = 0
                    attempt++
                }
             }
        }
    }
}

/** Un refus net ne change pas d'avis dans la seconde : inutile d'insister, une autre source attend peut-être. */
private object Refusals : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if ((info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode in 400..499) C.TIME_UNSET else super.getRetryDelayMsFor(info)
}

private fun httpCode(error: PlaybackException): Int? =
    generateSequence<Throwable>(error) { it.cause }.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

@Composable
private fun Controls(
    info: PlayInfo, position: Long, duration: Long, buffered: Long, playing: Boolean, bar: FocusRequester,
    onSeek: (Int, Int) -> Unit, onToggle: () -> Unit, onTracks: () -> Unit, onRestart: () -> Unit, onNext: (() -> Unit)?
) = Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Night.copy(alpha = 0.92f)))).padding(Edge, 70.dp, Edge, EdgeY)) {
    T(info.title, Type.title, lines = 1)
    if (info.label.isNotEmpty()) T(info.label, color = Muted, lines = 1)
    var focused by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val share = if (duration > 0) position.toFloat() / duration else 0f
    Row(Modifier.padding(top = 14.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Glyph(if (playing) Icon.PAUSE else Icon.PLAY, 22.dp)
        T(formatClock(position), Type.strong)
        Box(
            Modifier.weight(1f).height(28.dp).focusProperties { down = first }.focusRequester(bar).onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                when (native.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (native.repeatCount == 0) onToggle(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { onSeek(-1, native.repeatCount); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { onSeek(1, native.repeatCount); true }
                    else -> false
                }
            }.focusableQuiet(),
            Alignment.CenterStart
        ) {
            val height = if (focused) 8.dp else 5.dp
            Box(Modifier.fillMaxWidth().height(height).background(Ink.copy(alpha = 0.22f), CircleShape))
            if (duration > 0) Box(Modifier.fillMaxWidth((buffered.toFloat() / duration).coerceIn(0f, 1f)).height(height).background(Ink.copy(alpha = 0.22f), CircleShape))
            Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).height(height).background(Lamp, CircleShape))
            if (focused) Box(Modifier.fillMaxWidth(share.coerceIn(0.01f, 1f)).height(20.dp), Alignment.CenterEnd) { Box(Modifier.size(20.dp).background(Ink, CircleShape)) }
        }
        T("-" + formatClock(duration - position), Type.strong, color = Muted)
    }
    Row(Modifier.padding(top = 12.dp).focusGroup(), Arrangement.spacedBy(12.dp)) {
        Button("Langues et sous-titres", onTracks, Modifier.focusRequester(first), icon = Icon.SPEECH)
        Button("Depuis le début", onRestart, icon = Icon.RESTART)
        if (onNext != null) Button("Épisode suivant", onNext, icon = Icon.NEXT, primary = share > WATCHED)
    }
}

@Composable
private fun TrackPanel(tracks: Tracks, silent: Boolean, onChoose: (TrackSelectionOverride) -> Unit, onSilent: () -> Unit, onClose: () -> Unit) = SidePanel("Langues et sous-titres", onClose) {
    val audio = choices(tracks, C.TRACK_TYPE_AUDIO)
    val text = choices(tracks, C.TRACK_TYPE_TEXT)
    LazyColumn(Modifier.fillMaxHeight(), contentPadding = PaddingValues(bottom = 40.dp)) {
        item { T("Son", Type.heading, Modifier.padding(bottom = 4.dp)) }
        if (audio.isEmpty()) item { T("Aucune piste lisible sur cette télé", Type.small, color = Muted) }
        audio.forEachIndexed { i, c -> item { Choice(c.label, { onChoose(c.override) }, c.detail.ifEmpty { null }, c.chosen, initial = i == 0) } }
        item { T("Sous-titres", Type.heading, Modifier.padding(top = 18.dp, bottom = 4.dp)) }
        item { Choice("Aucun", onSilent, chosen = silent || text.none { it.chosen }, initial = audio.isEmpty()) }
        text.forEach { c -> item { Choice(c.label, { onChoose(c.override) }, c.detail.ifEmpty { null }, c.chosen && !silent) } }
    }
}

/** Compte à rebours avant l'épisode suivant : OK le lance, Retour l'arrête. */
@Composable
private fun NextEpisode(next: tv.seance.core.Episode, auto: Boolean, onNext: () -> Unit, onStop: () -> Unit) {
    var left by remember { mutableIntStateOf(COUNTDOWN) }
    LaunchedEffect(Unit) {
        if (!auto) return@LaunchedEffect
        while (left > 0) {
            delay(1000)
            left--
        }
        onNext()
    }
    Box(Modifier.fillMaxSize().background(Night)) {
        Picture(next.still?.replace("/w300/", "/w1280/"), Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to Night, 1f to Night.copy(alpha = 0.35f))))
        Row(Modifier.align(Alignment.CenterStart).padding(start = Edge), Arrangement.spacedBy(36.dp), Alignment.CenterVertically) {
            Hall(180.dp, scene = Scenes.emptying)
            Column {
                T(if (auto) "Dans $left s, ${next.code}" else "Ensuite, ${next.code}", Type.strong, color = Lamp)
                T(next.title, Type.hero, lines = 2)
                Row(Modifier.padding(top = 20.dp), Arrangement.spacedBy(12.dp)) {
                    Button("Lancer maintenant", onNext, icon = Icon.PLAY, primary = true, initial = true)
                    Button("Arrêter ici", onStop)
                }
            }
        }
    }
}
