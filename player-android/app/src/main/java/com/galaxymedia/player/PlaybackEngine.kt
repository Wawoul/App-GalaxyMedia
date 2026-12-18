package com.galaxymedia.player

import android.annotation.SuppressLint
import android.os.SystemClock
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val DEFAULT_IMAGE_MS = 10_000L
private const val DEFAULT_URL_MS = 30_000L
// Floor between attempts when an item fails to play, so an undecodable file
// can't spin the playlist loop at full CPU.
private const val ERROR_RETRY_MS = 5_000L
// Ceiling for a video with no declared duration. Longer than any realistic
// signage clip, but finite: without it a decoder that stalls without raising an
// error strands the screen on one frame indefinitely.
private const val MAX_VIDEO_MS = 30 * 60_000L
private const val STALL_CHECK_MS = 5_000L
private const val STALL_CHECKS = 12 // a minute without moving = stuck
private const val SEEK_COOLDOWN_MS = 3_000L
private const val SEEK_SETTLE_MS = 1_000L

/**
 * One rectangular region playing its own playlist loop (images, videos, URLs).
 * A fullscreen playlist is just a single zone covering the whole root.
 */
@SuppressLint("SetJavaScriptEnabled")
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class) // PlayerView.setKeepContentOnPlayerReset
private class ZonePlayer(
    context: Context,
    val container: FrameLayout,
    private val cache: MediaCache,
    private val scope: CoroutineScope,
    private val onItemChanged: ((String?) -> Unit)?,
    private val onItemPlayed: ((String?) -> Unit)?,
) {
    private val appContext: Context = context.applicationContext
    private val match = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
    )
    private val imageView = ImageView(context).apply {
        layoutParams = match
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }
    private val exoPlayer = ExoPlayer.Builder(context).build()
    // Inflated (not constructed) so surface_type=texture_view applies - see
    // res/layout/zone_player_view.xml for why screenshots need TextureView.
    private val playerView = (
        LayoutInflater.from(context).inflate(R.layout.zone_player_view, container, false) as PlayerView
        ).apply {
        layoutParams = match
        useController = false
        player = exoPlayer
        setKeepContentOnPlayerReset(true) // hold the last frame between files instead of going black
        visibility = View.GONE
    }
    // URL items: JS on (dashboards need it), everything else off (SPEC §8).
    private val webView = WebView(context).apply {
        layoutParams = match
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setGeolocationEnabled(false)
        settings.mediaPlaybackRequiresUserGesture = false
        visibility = View.GONE
    }
    private var loop: Job? = null

    init {
        container.addView(playerView)
        container.addView(webView)
        container.addView(imageView)
    }

    /** Starts the loop; returns false when there is nothing playable. */
    fun play(playlist: ManifestPlaylist?, sync: SyncInfo? = null): Boolean {
        loop?.cancel()
        resetPlayer()
        val items = playlist?.items?.filter { it.type == "url" || cache.isCached(it) } ?: emptyList()
        if (items.isEmpty()) {
            onItemChanged?.invoke(null)
            hideAll()
            return false
        }
        // In a synchronised group only pictures and videos take part: a web page has no timeline.
        val timeline = items.filter { it.type == "video" || it.type == "image" }
        if (sync != null && timeline.isNotEmpty()) {
            sync.wall?.let { applyWall(it) }
            loop = scope.launch { runSynced(timeline, sync) }
            return true
        }
        loop = scope.launch {
            var index = 0
            while (true) {
                val item = items[index % items.size]
                val label = item.name ?: item.url ?: item.mediaId
                // Two different questions, so two callbacks. "What is on screen
                // right now" must be answered when the item STARTS, or the
                // dashboard reads blank for the whole of a video. "What actually
                // played" is proof-of-play, and a file ExoPlayer rejected must
                // not be billed as a play.
                onItemChanged?.invoke(label)
                val played = try {
                    when (item.type) {
                        // A lone video is repeated by the player itself, so there is no gap at all.
                        "video" -> if (items.size == 1 && item.durationMs == null) loopVideo(item, label) else playVideo(item)
                        "image" -> showImage(item)
                        "url" -> showUrl(item)
                        else -> {
                            delay(1_000)
                            false
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // how the loop is meant to stop
                } catch (e: Throwable) {
                    // One item that cannot be shown on this device (an unsupported codec, a
                    // missing class on an old Android, memory) must not end the whole player:
                    // note it for the portal ("Last crash", marked as recovered), skip it,
                    // and move on to the next item.
                    runCatching { CrashReporter.recordHandled(appContext, e) }
                    delay(ERROR_RETRY_MS)
                    false
                }
                if (played) onItemPlayed?.invoke(label)
                index++
            }
        }
        return true
    }

    /**
     * Video wall: show only [wall] (this screen's part) of the picture. The picture is stretched over
     * the panel first, then the views are scaled up from the top-left corner and shifted, so the other
     * screens' parts fall outside and are clipped. For a good result the video should be the shape of
     * the whole wall; any other shape is stretched to fit it.
     */
    private fun applyWall(wall: WallRect) {
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
        imageView.scaleType = ImageView.ScaleType.FIT_XY
        container.clipChildren = true
        fun place() {
            if (container.width <= 0) return
            val p = WallMath.place(wall, container.width.toFloat(), container.height.toFloat())
            for (view in listOf<View>(playerView, imageView)) {
                view.pivotX = 0f
                view.pivotY = 0f
                view.scaleX = p.scaleX
                view.scaleY = p.scaleY
                view.translationX = p.shiftX
                view.translationY = p.shiftY
            }
        }
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        place()
    }

    private fun hideAll() {
        imageView.visibility = View.GONE
        playerView.visibility = View.GONE
        webView.visibility = View.GONE
        exoPlayer.stop()
    }

    /** Undo whatever the previous loop set on the shared video player. */
    private fun resetPlayer() {
        exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
        exoPlayer.setPlaybackSpeed(1f)
    }

    private fun showVideoSurface(item: ManifestItem) {
        playerView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        webView.visibility = View.GONE
        exoPlayer.volume = if (item.muted) 0f else 1f
    }

    /**
     * One video, repeated by ExoPlayer itself: the decoder is never torn down, so the loop has no
     * black frame or pause. Each time round still counts as a play. Returns (false) only if the
     * file fails, so the outer loop can retry it.
     */
    private suspend fun loopVideo(item: ManifestItem, label: String?): Boolean {
        showVideoSurface(item)
        exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
        exoPlayer.setMediaItem(MediaItem.fromUri(cache.fileFor(item).toURI().toString()))
        exoPlayer.prepare()
        exoPlayer.play()
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) onItemPlayed?.invoke(label)
            }
        }
        exoPlayer.addListener(listener)
        try {
            // Ends only on an error, or if the position stops moving (a decoder can wedge silently).
            var last = -1L
            var stuck = 0
            while (exoPlayer.playerError == null && stuck < STALL_CHECKS) {
                delay(STALL_CHECK_MS)
                val at = exoPlayer.currentPosition
                stuck = if (at == last) stuck + 1 else 0
                last = at
            }
        } finally {
            exoPlayer.removeListener(listener)
        }
        resetPlayer()
        exoPlayer.stop()
        delay(ERROR_RETRY_MS)
        return false
    }

    /** How long an item lasts on the shared timeline. */
    private suspend fun timelineMs(item: ManifestItem): Long {
        item.durationMs?.let { return it }
        if (item.type != "video") return DEFAULT_IMAGE_MS
        return withContext(Dispatchers.IO) {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(cache.fileFor(item).absolutePath)
                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } catch (e: RuntimeException) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        } ?: DEFAULT_IMAGE_MS
    }

    /**
     * Synchronised playback: look up where the group should be on the server's clock, show that,
     * and keep a video on time by playing a few percent fast or slow (jumping only if far out).
     */
    private suspend fun runSynced(items: List<ManifestItem>, sync: SyncInfo) {
        val durations = items.map { timelineMs(it).coerceAtLeast(1_000) }
        val loopMs = sync.loopMs?.takeIf { it > 0 } ?: durations.sum()
        var shown = -1
        var cycle = -1L
        var label: String? = null
        var ok = false // whether what is on screen actually played (for proof-of-play)
        // A jump takes a slow box a while to complete, so it lands behind. `lead` learns by how
        // much and aims that far ahead; without it a slow box would jump again and again.
        var lead = 0L
        var jumpedAt = 0L
        var settling = false
        fun jump(offsetMs: Long, lengthMs: Long) {
            exoPlayer.seekTo((offsetMs + lead) % lengthMs.coerceAtLeast(1))
            jumpedAt = SystemClock.elapsedRealtime()
            settling = true
        }
        while (true) {
            try {
                val slot = SyncMath.slotAt(ServerClock.now(), durations, loopMs)
                val item = items[slot.index]
                val length = durations[slot.index]
                val newPass = slot.cycle != cycle
                if (slot.index != shown || (newPass && item.type != "video")) {
                    if (label != null && ok) onItemPlayed?.invoke(label)
                    label = item.name ?: item.mediaId
                    onItemChanged?.invoke(label)
                    shown = slot.index
                    cycle = slot.cycle
                    if (item.type == "video") {
                        showVideoSurface(item)
                        // Alone on the timeline it repeats in place, so the wrap is seamless.
                        exoPlayer.repeatMode = if (items.size == 1) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                        exoPlayer.setPlaybackSpeed(1f)
                        exoPlayer.setMediaItem(MediaItem.fromUri(cache.fileFor(item).toURI().toString()))
                        exoPlayer.prepare()
                        jump(slot.offsetMs, length)
                        exoPlayer.play()
                        ok = true
                    } else {
                        ok = showImage(item, hold = false)
                    }
                } else if (item.type == "video") {
                    if (newPass) {
                        cycle = slot.cycle
                        if (ok) onItemPlayed?.invoke(label)
                    }
                    val videoMs = exoPlayer.duration.takeIf { it > 0 } ?: length
                    val now = SystemClock.elapsedRealtime()
                    if (exoPlayer.playerError != null) {
                        ok = false
                        delay(ERROR_RETRY_MS)
                        shown = -1 // load it again
                    } else if (exoPlayer.playbackState == Player.STATE_ENDED) {
                        if (slot.offsetMs < videoMs - SyncMath.SEEK_BEYOND_MS) jump(slot.offsetMs, videoMs)
                    } else if (exoPlayer.playbackState == Player.STATE_READY) {
                        val drift = SyncMath.wrap(slot.offsetMs - exoPlayer.currentPosition, videoMs)
                        if (!settling || now - jumpedAt >= SEEK_SETTLE_MS) {
                            if (settling) lead = SyncMath.nextLead(lead, drift)
                            settling = false
                            when (val fix = SyncMath.correct(drift, videoMs)) {
                                is SyncMath.Correction.Seek ->
                                    if (now - jumpedAt >= SEEK_COOLDOWN_MS) jump(slot.offsetMs, videoMs)
                                is SyncMath.Correction.Speed -> exoPlayer.setPlaybackSpeed(fix.rate)
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // As in the ordinary loop: one bad item must not end the whole player.
                runCatching { CrashReporter.recordHandled(appContext, e) }
                ok = false
                delay(ERROR_RETRY_MS)
            }
            delay(200)
        }
    }

    /** @return true if the image was decoded and shown, false if the file is unusable. */
    private suspend fun showImage(item: ManifestItem, hold: Boolean = true): Boolean {
        // Stop the previous frame's animated GIF/WebP before swapping - the
        // playlist loop swaps images every ~10s by default, and each unstopped
        // AnimatedImageDrawable keeps decoding in the background otherwise,
        // piling up native decoder/frame-buffer memory on a TV box.
        // The animated-image classes do not exist before Android 9: touching them (even just to
        // test "is this an animated image?") crashed the whole app on 7.x boxes, so they live in
        // Api28 and are only reached behind this check.
        if (android.os.Build.VERSION.SDK_INT >= 28) Api28.stop(imageView.drawable)
        val file = cache.fileFor(item)
        // ImageDecoder (API 28+) animates GIF/WebP; older TVs get the first frame.
        val shown = if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching {
                val drawable = withContext(Dispatchers.IO) { Api28.decode(file) }
                // A rapid second "reload" cancels this loop mid-decode; without
                // this the stale frame would still be pushed into a view the new
                // loop has already taken over.
                currentCoroutineContext().ensureActive()
                imageView.setImageDrawable(drawable)
                Api28.start(drawable)
                true
            }.getOrDefault(false)
        } else false
        if (!shown) {
            // Decode off the main thread: a large JPEG on a slow TV box otherwise
            // blocks the UI long enough to risk an ANR. Decoded at roughly screen size: a phone
            // photo is 12 megapixels (~48MB as a bitmap), which a 1-2GB TV box with a small
            // per-app heap cannot hold - and nobody can see more detail than the screen has.
            val bitmap = withContext(Dispatchers.IO) { decodeForScreen(file.absolutePath) }
            if (bitmap == null) {
                // Undecodable file. Returning early here used to skip the delay
                // below as well, so a zone whose only item is a corrupt image
                // span the loop at full CPU - and it was still billed as a play.
                delay(ERROR_RETRY_MS)
                return false
            }
            // Recycle the outgoing bitmap: on API 24-27 nothing else frees it, and
            // the playlist swaps images every few seconds for weeks at a time.
            val previous = (imageView.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            imageView.setImageBitmap(bitmap)
            if (previous != null && previous != bitmap && !previous.isRecycled) previous.recycle()
        }
        imageView.visibility = View.VISIBLE
        playerView.visibility = View.GONE
        webView.visibility = View.GONE
        exoPlayer.stop()
        if (hold) delay(item.durationMs ?: DEFAULT_IMAGE_MS)
        return true
    }

    /**
     * Decodes a picture no larger than about the screen, and never throws: a bitmap that is too big
     * for this box's memory is retried at half the size rather than ending the app.
     */
    private fun decodeForScreen(path: String): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(path, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null // not an image this device can read
        val metrics = appContext.resources.displayMetrics
        val target = maxOf(metrics.widthPixels, metrics.heightPixels).coerceIn(1280, 2560)
        var sample = 1
        while (longest / (sample * 2) >= target) sample *= 2
        repeat(3) {
            try {
                return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (e: OutOfMemoryError) {
                sample *= 2
            } catch (e: RuntimeException) {
                return null
            }
        }
        return null
    }

    /** @return true if the page/stream was shown, false if it could not play. */
    private suspend fun showUrl(item: ManifestItem): Boolean {
        val url = item.url ?: run {
            // A url item with no url is representable in the manifest, and the
            // cache filter lets url items through unchecked. Returning with no
            // delay would spin the loop at full CPU on a single-item playlist -
            // every other failure path has this floor.
            delay(ERROR_RETRY_MS)
            return false
        }
        if (isStreamUrl(url)) return playStream(item, url)
        webView.loadUrl(url)
        webView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        playerView.visibility = View.GONE
        exoPlayer.stop()
        delay(item.durationMs ?: DEFAULT_URL_MS)
        webView.loadUrl("about:blank")
        return true
    }

    private fun isStreamUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    /**
     * Live stream (HLS/DASH) straight off the network - can't be cached, so it
     * needs connectivity. The periodic restart at the end of each duration also
     * recovers from stalled streams. Skipped quickly when unreachable.
     *
     * @return true if the stream played, false if it never connected - a dead
     * origin must not be billed as an hour of playback while the screen is black.
     */
    private suspend fun playStream(item: ManifestItem, url: String): Boolean {
        playerView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        webView.visibility = View.GONE
        exoPlayer.volume = if (item.muted) 0f else 1f

        // A plain flag polled in slices, NOT a deferred that gets awaited:
        // Player.Listener callbacks arrive on the main thread, which is the same
        // thread this loop runs on, so awaiting here would park the only thread
        // able to complete it. @Volatile because the flag is still written from
        // the player's callback and read here.
        var failed = false
        val listener = object : Player.Listener {
            override fun onPlayerErrorChanged(error: androidx.media3.common.PlaybackException?) {
                if (error != null) failed = true
            }
        }
        // prepare() first, then the listener - same ordering as playVideo. The
        // player is reused between items, so a listener attached beforehand also
        // sees the previous item's state changes. The playerError check below
        // covers a stream that fails during prepare().
        exoPlayer.setMediaItem(MediaItem.fromUri(url))
        exoPlayer.prepare()
        exoPlayer.play()
        exoPlayer.addListener(listener)
        try {
            if (exoPlayer.playerError != null) failed = true
            // Run for the configured duration (default 1 hour - a single-item
            // playlist just restarts it, so it is effectively continuous with a
            // periodic self-heal), but abandon early if the stream dies. Polling
            // in short slices keeps the thread free to deliver that callback.
            val until = SystemClock.elapsedRealtime() + (item.durationMs ?: 3_600_000L)
            while (!failed && SystemClock.elapsedRealtime() < until) {
                delay(1_000)
            }
        } finally {
            exoPlayer.removeListener(listener)
            exoPlayer.stop()
        }
        if (failed) delay(ERROR_RETRY_MS)
        return !failed
    }

    /** @return true if the item played, false if ExoPlayer rejected it. */
    private suspend fun playVideo(item: ManifestItem): Boolean {
        playerView.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        webView.visibility = View.GONE
        exoPlayer.volume = if (item.muted) 0f else 1f

        // prepare() and play() BEFORE the listener is attached. Attaching first
        // seemed safer - it would catch a file that fails instantly - but this
        // player is reused across items and stop()ped between them, so a listener
        // added before prepare() also sees the tail of the previous item's state
        // changes. That consumed the wait immediately or swallowed the real end,
        // and the loop stopped recording plays entirely while the video kept
        // playing. The fast-failure case is covered by the playerError check
        // inside awaitPlaybackEnd instead, which needs no reordering.
        exoPlayer.setMediaItem(MediaItem.fromUri(cache.fileFor(item).toURI().toString()))
        exoPlayer.prepare()
        exoPlayer.play()
        val fixed = item.durationMs
        val ok = if (fixed != null) {
            delay(fixed)
            true
        } else {
            awaitPlaybackEnd()
        }
        // Deliberately not stopped after a good play: stopping releases the decoder and blanks the
        // screen until the next file starts. The next item replaces it (or stops it) itself.
        if (!ok) exoPlayer.stop()
        // A file ExoPlayer can't decode fails instantly. Without this floor, a
        // zone whose only item is corrupt re-enters the loop immediately and
        // pegs a CPU core while emitting hundreds of play records a second.
        if (!ok) delay(ERROR_RETRY_MS)
        return ok
    }

    /**
     * Runs [start] with a listener already attached, then waits for playback to
     * end.
     *
     * @return true if it reached the end, false if it errored or never started.
     */
    /**
     * Waits for the current item to finish.
     *
     * suspendCancellableCoroutine, NOT a deferred that gets awaited: listener
     * callbacks arrive on the main thread, which is the thread this loop runs
     * on, so awaiting would park the only thread able to complete it.
     *
     * The timeout is a backstop for a decoder that wedges silently; a real item
     * ends via the listener long before it.
     */
    private suspend fun awaitPlaybackEnd(): Boolean =
        withTimeoutOrNull(MAX_VIDEO_MS) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) {
                            exoPlayer.removeListener(this)
                            if (continuation.isActive) continuation.resume(true)
                        }
                    }

                    override fun onPlayerErrorChanged(error: androidx.media3.common.PlaybackException?) {
                        if (error != null) {
                            exoPlayer.removeListener(this)
                            if (continuation.isActive) continuation.resume(false) // skip broken file
                        }
                    }
                }
                exoPlayer.addListener(listener)
                continuation.invokeOnCancellation { exoPlayer.removeListener(listener) }
                // Covers a file that already failed during prepare(), which is
                // the case attaching the listener earlier was meant to catch -
                // without the reordering that broke normal playback.
                exoPlayer.playerError?.let {
                    exoPlayer.removeListener(listener)
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        } ?: false

    fun release() {
        loop?.cancel()
        exoPlayer.release()
        // A detached WebView keeps its renderer, JS timers and network activity
        // running. Layout re-syncs build new ZonePlayers, so without this the
        // dead ones accumulate until a 1 GB TV box OOMs after days of uptime.
        webView.loadUrl("about:blank")
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
    }
}

/**
 * Renders whatever is on screen: a fullscreen playlist or a multi-zone layout
 * (SPEC §4). Zones are independent ZonePlayers; the ticker is a marquee.
 */
class PlaybackEngine(
    private val context: Context,
    private val root: FrameLayout,
    private val cache: MediaCache,
    private val scope: CoroutineScope,
    private val onItemChanged: (String?) -> Unit,
    private val onItemPlayed: (String?) -> Unit,
) {
    private val zonePlayers = mutableListOf<ZonePlayer>()
    private val zoneViews = mutableListOf<View>()

    private fun clear() {
        zonePlayers.forEach { it.release() }
        zonePlayers.clear()
        zoneViews.forEach { root.removeView(it) }
        zoneViews.clear()
    }

    private fun addZoneContainer(x: Double, y: Double, w: Double, h: Double): FrameLayout {
        val container = FrameLayout(context)
        zoneViews.add(container)
        root.addView(container, 0) // behind status/badge overlays
        // Position once the root is measured (TV resolution is fixed after boot).
        root.post {
            container.layoutParams = FrameLayout.LayoutParams(
                (root.width * w).toInt(),
                (root.height * h).toInt(),
            ).apply {
                leftMargin = (root.width * x).toInt()
                topMargin = (root.height * y).toInt()
            }
        }
        return container
    }

    /** Fullscreen playlist; returns false when there is nothing playable. */
    fun play(playlist: ManifestPlaylist?, sync: SyncInfo? = null): Boolean {
        clear()
        if (playlist == null) {
            onItemChanged(null)
            return false
        }
        val zone = ZonePlayer(context, addZoneContainer(0.0, 0.0, 1.0, 1.0), cache, scope, onItemChanged, onItemPlayed)
        zonePlayers.add(zone)
        val playing = zone.play(playlist, sync)
        if (!playing) clear()
        return playing
    }

    /** Multi-zone layout; returns false when no zone has playable content. */
    fun playLayout(layout: ManifestLayout?): Boolean {
        clear()
        if (layout == null) {
            onItemChanged(null)
            return false
        }
        var anyPlaying = false
        for (zone in layout.zones) {
            val texts = zone.tickerTexts.orEmpty()
            if (texts.isNotEmpty()) {
                // Ticker zones are identified by content (custom layouts name them ticker0, ticker1…).
                addTicker(zone, texts)
                anyPlaying = true
            } else {
                val container = addZoneContainer(zone.x, zone.y, zone.w, zone.h)
                // Only the main zone reports "now playing" to the dashboard, and
                // only it contributes proof-of-play - otherwise a four-zone layout
                // would bill four simultaneous plays for one screen.
                val isMain = zone.key == "main"
                val player = ZonePlayer(
                    context, container, cache, scope,
                    if (isMain) onItemChanged else null,
                    if (isMain) onItemPlayed else null,
                )
                zonePlayers.add(player)
                if (player.play(zone.playlist)) anyPlaying = true
            }
        }
        if (!anyPlaying) {
            clear()
            onItemChanged(null)
        }
        return anyPlaying
    }

    private fun addTicker(zone: LayoutZone, texts: List<String>) {
        val container = addZoneContainer(zone.x, zone.y, zone.w, zone.h)
        container.setBackgroundColor(Color.BLACK)
        val ticker = TextView(context).apply {
            text = texts.joinToString("      •      ")
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1 // forever
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            )
            isSelected = true // required for marquee to run
        }
        container.addView(ticker)
    }

    fun stop() {
        clear()
    }

    fun release() {
        clear()
    }
}
