package top.rootu.lampa.movixio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import top.rootu.lampa.MainActivity
import top.rootu.lampa.R

/**
 * What a phone knows of the video that plays: headphones' and the lock screen's buttons drive it, and with the screen
 * off [MxPlayService] keeps the app at work, with the player's card in the notifications. TV boxes have none: a box
 * that goes to sleep stops, and its remote's buttons are the page's.
 */
@OptIn(UnstableApi::class)
internal object MxSession {
    private const val TAG = "MxSession"
    private const val CHANNEL = "mx_play"
    const val NOTE = 4310
    /** paused with the screen off for so long: the app no longer holds the phone */
    private const val IDLE_MS = 10 * 60_000L
    /** One episode is over with the screen off and the page looks for the next one. */
    private const val NEXT_MS = 90_000L

    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var session: MediaSession? = null
    private var player: Player? = null
    private var title = ""
    private var sub = ""
    private var art = ""
    private var picture: Bitmap? = null
    private var next = false
    var away = false         // the screen is off: the service works
        private set

    fun open(c: Context, p: Player) {
        main.removeCallbacks(shut)
        ctx = c.applicationContext
        player = p
        if (session == null) session = MediaSession(c.applicationContext, "Movixio").apply {
            setCallback(callback, main)
            isActive = true
        }
        update()
    }

    /** The page's words for what plays: the title, "S1 E4 · name", its picture, whether an episode follows. */
    fun about(title: String, sub: String, art: String, next: Boolean) {
        this.title = title
        this.sub = sub
        this.next = next
        if (this.art != art) {
            this.art = art
            picture = null
            load(art)
        }
        update()
    }

    /** With the screen off not at once: the next episode may follow, and Android starts no service from there. */
    fun close() {
        main.removeCallbacks(shut)
        if (away) {
            awake()
            main.postDelayed(shut, NEXT_MS)
        } else shut.run()
    }

    fun closeNow() {
        main.removeCallbacks(shut)
        shut.run()
    }

    private val shut = Runnable {
        background(false)
        session?.release()
        session = null
        player = null
        picture = null
        title = ""
        sub = ""
        art = ""
    }

    /** Between two episodes nothing plays, and the phone would fall asleep before the page has opened the next. */
    private fun awake() {
        val c = ctx ?: return
        try {
            val w = wake ?: (c.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "movixio:next").apply { setReferenceCounted(false) }.also { wake = it }
            w.acquire(NEXT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "wake", e)
        }
    }

    private var wake: PowerManager.WakeLock? = null

    /** The screen went off with the video playing, or the viewer is back. */
    fun background(on: Boolean) {
        val c = ctx ?: return
        if (away == on) return
        away = on
        main.removeCallbacks(idle)
        if (!on) wake?.release()
        try {
            if (on) ContextCompat.startForegroundService(c, Intent(c, MxPlayService::class.java))
            // Asked for and not there yet: Android closes an app whose service is stopped before it has shown its
            // notification. That one goes by itself (onStartCommand).
            else if (MxPlayService.shown) {
                MxPlayService.shown = false
                c.stopService(Intent(c, MxPlayService::class.java))
            }
        } catch (e: Exception) {
            Log.w(TAG, "service", e)
        }
    }

    private val idle = Runnable { background(false) }

    fun update() {
        val s = session ?: return
        val p = player ?: return
        val playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        val c = ctx
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or
                        (if (next) PlaybackState.ACTION_SKIP_TO_NEXT else 0L),
                )
                .addCustomAction("back", c?.getString(R.string.mx_back10) ?: "-10", R.drawable.ic_mx_pip_back)
                .addCustomAction("fwd", c?.getString(R.string.mx_fwd10) ?: "+10", R.drawable.ic_mx_pip_fwd)
                .setState(
                    when {
                        !playing -> PlaybackState.STATE_PAUSED
                        p.playbackState == Player.STATE_BUFFERING -> PlaybackState.STATE_BUFFERING
                        else -> PlaybackState.STATE_PLAYING
                    },
                    p.currentPosition, if (p.isPlaying) p.playbackParameters.speed else 0f,
                )
                .build(),
        )
        s.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, name())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, sub)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (p.duration == C.TIME_UNSET || p.isCurrentMediaItemLive) -1L else p.duration)
                .apply { picture?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build(),
        )
        if (!away || c == null) return
        main.removeCallbacks(idle)
        if (!playing) main.postDelayed(idle, IDLE_MS)
        if (p.playbackState == Player.STATE_ENDED) awake()
        try {
            (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTE, note(c))
        } catch (e: Exception) {
            Log.w(TAG, "note", e)
        }
    }

    private fun name() = title.ifEmpty { ctx?.getString(R.string.app_name) ?: "Movixio" }

    private fun load(u: String) {
        val c = ctx ?: return
        if (!u.startsWith("http")) return
        try {
            Glide.with(c).asBitmap().load(u).override(640, 360).into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(b: Bitmap, t: Transition<in Bitmap>?) {
                    if (art != u) return
                    picture = b.copy(Bitmap.Config.ARGB_8888, false) // Glide takes its own back
                    update()
                }

                override fun onLoadCleared(d: Drawable?) = Unit
            })
        } catch (e: Exception) {
            Log.w(TAG, "art", e)
        }
    }

    fun note(c: Context): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, c.getString(R.string.mx_play_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
            Notification.Builder(c, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(c)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        fun action(cmd: String, icon: Int, name: Int, code: Int) {
            val pi = PendingIntent.getService(c, code, Intent(c, MxPlayService::class.java).setAction(cmd), flags)
            @Suppress("DEPRECATION")
            b.addAction(Notification.Action.Builder(icon, c.getString(name), pi).build())
        }
        val playing = player?.playWhenReady == true
        action("back", R.drawable.ic_mx_pip_back, R.string.mx_back10, 41)
        if (playing) action("pause", R.drawable.ic_mx_pip_pause, R.string.mx_pause, 42) else action("play", R.drawable.ic_mx_pip_play, R.string.mx_play, 43)
        action("fwd", R.drawable.ic_mx_pip_fwd, R.string.mx_fwd10, 44)
        val open = Intent(c, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        b.setSmallIcon(R.drawable.ic_mx_play)
            .setContentTitle(name())
            .setContentText(sub)
            .setLargeIcon(picture)
            .setContentIntent(PendingIntent.getActivity(c, 45, open, flags))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setShowWhen(false)
            .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1, 2))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    fun command(cmd: String?) {
        val p = player ?: return
        when (cmd) {
            "play" -> p.play()
            "pause" -> p.pause()
            "back" -> p.seekTo(maxOf(0L, p.currentPosition - 10_000))
            "fwd" -> p.seekTo(p.currentPosition + 10_000)
            "next" -> MxPlayer.ask("next")
        }
    }

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = command("play")
        override fun onPause() = command("pause")
        override fun onStop() = command("pause")
        override fun onRewind() = command("back")
        override fun onFastForward() = command("fwd")
        override fun onSkipToNext() = command("next")
        override fun onCustomAction(action: String, extras: Bundle?) = command(action)
        override fun onSeekTo(pos: Long) { player?.seekTo(pos) }
    }
}

/** Holds the app at work while its sound plays with the screen off. */
class MxPlayService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(MxSession.NOTE, MxSession.note(this)) // first of all: Android waits for it
        shown = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(MxSession.NOTE, MxSession.note(this))
        MxSession.command(intent?.action)
        if (!MxSession.away) { // the viewer was back before the service was there
            shown = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shown = false
        super.onDestroy()
    }

    companion object {
        /** its notification is there: it may be stopped (main thread) */
        internal var shown = false
    }
}
