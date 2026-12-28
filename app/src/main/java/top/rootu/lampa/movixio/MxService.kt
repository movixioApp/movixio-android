package top.rootu.lampa.movixio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.net.wifi.WifiManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import top.rootu.lampa.MainActivity
import top.rootu.lampa.R

/**
 * Keeps the downloads going with the app in the background or closed: a foreground service with the progress in
 * a notification. It stops itself when there is nothing it can do now (all done, paused, waiting for Wi-Fi or for
 * the network) and leaves a job to the system that starts it again when the network is back.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class MxService : Service(), MxEngine.Listener {
    private val main = Handler(Looper.getMainLooper())
    private var lastNotify = 0L
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var stopping = false
    private var lastWatchdog = 0L
    private var pausedByNote = false
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        channels(this)
        startForeground(NOTE_ID, progressNote())
        MxEngine.listener = this
        MxNet.init(this)
        MxEngine.start(this)
        locks(true)
        watchdog(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (stopping) { // started again on the way out: stay
            stopping = false
            alive = true
            startForeground(NOTE_ID, progressNote())
        }
        when (intent?.action) {
            ACTION_PAUSE -> {
                pausedByNote = true
                MxEngine.command("pauseAll", emptyList())
            }
            ACTION_RESUME -> MxEngine.command("resumeAll", emptyList())
        }
        MxEngine.kick()
        return START_STICKY
    }

    /**
     * The app swiped away from the recent apps. The service goes on by itself, but some phones end the whole app with
     * its task: then the job brings the downloads back within a minute or so, not at the next 15-minute check.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (alive) schedule(this, JobInfo.NETWORK_TYPE_ANY, 60_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        alive = false
        if (MxEngine.listener === this) MxEngine.listener = null
        MxEngine.stop()
        locks(false)
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout")
    private fun locks(on: Boolean) {
        try {
            if (on) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "movixio:dl").apply { setReferenceCounted(false); acquire() }
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "movixio:dl").apply { setReferenceCounted(false); acquire() }
            } else {
                wake?.takeIf { it.isHeld }?.release()
                wifi?.takeIf { it.isHeld }?.release()
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------------------------------------ engine

    override fun onStatus(status: MxEngine.Status, seen: Long) {
        main.post {
            // A stop found before the last change (a resume from the notification, a new download) is out of date:
            // the step that change kicked answers again.
            if (status != MxEngine.Status.WORKING && seen != MxEngine.kicks()) return@post
            when (status) {
                MxEngine.Status.WORKING -> {
                    notifyProgress()
                    val now = System.currentTimeMillis()
                    if (now - lastWatchdog > 5 * 60_000L) {
                        lastWatchdog = now
                        watchdog(this)
                    }
                }
                MxEngine.Status.IDLE -> {
                    cancelJob(this)
                    finish(null)
                    if (pausedByNote) notifyStopped(paused = true)
                }
                MxEngine.Status.WAIT_WIFI -> finish(JobInfo.NETWORK_TYPE_UNMETERED)
                MxEngine.Status.WAIT_SPACE -> {
                    cancelJob(this)
                    finish(null)
                    notifyStopped(paused = false)
                }
                MxEngine.Status.WAIT_NET -> if (MxEngine.offlineFor() > 45_000) finish(JobInfo.NETWORK_TYPE_ANY) else notifyProgress()
            }
        }
    }

    override fun onDone(item: MxItem) {
        main.post { notifyDone(item) }
    }

    private fun finish(network: Int?) {
        if (stopping) return
        stopping = true
        alive = false
        network?.let { schedule(this, it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelfResult(lastStartId) // a start that came in meanwhile keeps it: onStartCommand takes it back
    }

    private fun notifyProgress() {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 1000) return
        lastNotify = now
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTE_ID, progressNote())
    }

    private fun openApp(page: String): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN, page)
        return PendingIntent.getActivity(this, page.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or immutable())
    }

    private fun serviceIntent(action: String): PendingIntent {
        val i = Intent(this, MxService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutable()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(this, 1, i, flags)
        else PendingIntent.getService(this, 1, i, flags)
    }

    private fun progressNote(): Notification =
        MxNote.progress(this, CH_PROGRESS, openApp("downloads"), serviceIntent(ACTION_PAUSE))

    /**
     * Left in the progress notice's place when the downloads stop for the user: paused from the notification (resume
     * is one tap away), or the phone is full. The service's next start puts the progress back; [tidy] takes it away
     * once nothing waits.
     */
    private fun notifyStopped(paused: Boolean) {
        pausedByNote = false
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (paused) {
            MxNote.paused(this, CH_PROGRESS, openApp("downloads"), serviceIntent(ACTION_RESUME))?.let { nm.notify(NOTE_ID, it) }
            return
        }
        val (count, short) = MxStore.tx {
            val p = items.filter { it.state == Q.SPACE }
            Pair(p.size, p.minOfOrNull { MxEngine.spaceShort(it) } ?: 0L)
        }
        if (count == 0) return
        val what = "$count " + Mx.plural(count, "загрузка", "загрузки", "загрузок")
        val text = "Освободите" + (if (short > 0) " ещё " + Mx.bytesText(short) else " место") +
            " — $what " + Mx.plural(count, "продолжится", "продолжатся", "продолжатся") + ", когда откроете приложение"
        val b = NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(ContextCompat.getColor(this, R.color.mx_accent))
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp("downloads"))
            .setContentTitle("Не хватает места на телефоне")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        nm.notify(NOTE_ID, b.build())
    }

    private fun nameOf(it: MxItem): String =
        if (it.kind == "episode" && it.season > 0) "${it.season} сезон, ${it.episode} серия" else ""

    /** One notice per series or film, updated as its episodes come in. */
    private fun notifyDone(it: MxItem) {
        val (done, all) = MxStore.tx {
            val g = items.filter { x -> x.group == it.group }
            Pair(g.count { x -> x.state == Q.DONE }, g.size)
        }
        val text = if (it.kind == "episode" && all > 1) {
            "Скачано $done из $all " + Mx.plural(all, "серии", "серий", "серий")
        } else if (it.kind == "episode") {
            nameOf(it) + " — скачана"
        } else {
            "Фильм скачан, его можно смотреть без интернета"
        }
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(ContextCompat.getColor(this, R.color.mx_accent))
            .setContentTitle(it.title)
            .setContentText(text)
            .setLargeIcon(MxNote.posterOf(this, it))
            .setAutoCancel(true)
            .setOnlyAlertOnce(done > 1)
            .setContentIntent(openApp("downloads"))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(DONE_BASE + (it.group.hashCode() and 0xffff), n)
    }

    companion object {
        const val EXTRA_OPEN = "movixio_open"
        private const val ACTION_PAUSE = "movixio.pause"
        private const val ACTION_RESUME = "movixio.resume"
        private const val CH_PROGRESS = "mx_downloads"
        private const val CH_DONE = "mx_done"
        private const val NOTE_ID = 7301
        private const val DONE_BASE = 7400
        private const val JOB_ID = 7302

        /** Started and not on its way out (a start in between must bring up a new one). */
        @Volatile
        private var alive = false

        private fun immutable() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        fun channels(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH_PROGRESS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CH_PROGRESS, "Загрузки", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
                )
            }
            if (nm.getNotificationChannel(CH_DONE) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CH_DONE, "Готовые загрузки", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }

        /** The paused / no-space notice goes once nothing waits that way (resumed or deleted in the app). */
        fun tidy(ctx: Context) {
            if (alive || MxStore.tx { items.any { it.state == Q.PAUSED || it.state == Q.SPACE } }) return
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTE_ID)
        }

        /** Starts the downloads if there is anything to do. */
        fun ensure(ctx: Context) {
            if (!Mx.enabled || !MxEngine.hasWork(ctx)) return
            if (alive && MxEngine.running()) {
                MxEngine.kick()
                return
            }
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MxService::class.java))
            } catch (e: Exception) {
                // the system did not let us start now (background limits): the job does it a bit later
                schedule(ctx, JobInfo.NETWORK_TYPE_ANY)
            }
        }

        /** The system starts us again when there is the network the downloads need. */
        fun schedule(ctx: Context, network: Int, laterMs: Long = 0) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, MxJobService::class.java))
                    .setRequiredNetworkType(network)
                    .setPersisted(true)
                    .apply { if (laterMs > 0) setMinimumLatency(laterMs) }
                    .build()
                js.schedule(job)
            } catch (_: Exception) {
            }
        }

        /**
         * While it works: a job a while ahead, renewed every few minutes. It only fires when the work stopped without
         * us (a reboot, the process killed) and goes on with the downloads.
         */
        fun watchdog(ctx: Context) = schedule(ctx, JobInfo.NETWORK_TYPE_ANY, 15 * 60_000L)

        fun cancelJob(ctx: Context) {
            try {
                (ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancel(JOB_ID)
            } catch (_: Exception) {
            }
        }
    }
}

/** The system's wake-up for [MxService.schedule]. */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
class MxJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        MxNet.init(this)
        MxService.ensure(this)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
