package top.rootu.lampa.movixio

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import top.rootu.lampa.BuildConfig
import top.rootu.lampa.R
import java.io.File
import kotlin.math.roundToInt

/**
 * The downloads' notification: the season or the film that is downloading now, as one bar for all its episodes, with
 * its poster. On Android 16 and later it is a progress-style notification that asks to be a Live Update (the chip in
 * the status bar, the top of the lock screen); before that, a plain one with a progress bar.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
internal object MxNote {
    private const val PER_EPISODE = 100 // the bar's length of one episode
    private const val MAX_SEGMENTS = 15 // Android 16 draws no more segments than this: a long season is grouped

    /** What the notification shows, read from the store in one go. */
    private class Now(
        val title: String,
        val text: String,
        val sub: String?,
        val count: Int,       // episodes in the bar (1 for a film)
        val value: Double,    // 0..1 of the whole season or film
        val unknown: Boolean, // nothing downloaded yet and the server is still preparing
        val poster: File?,
    ) {
        val percent: Int get() = (value * 100).toInt().coerceIn(0, 100)
    }

    // ------------------------------------------------------------------------------------------------ the progress

    fun progress(ctx: Context, channel: String, open: PendingIntent, pause: PendingIntent): Notification {
        val now = read() ?: return waiting(ctx, channel, open, pause)
        if (Build.VERSION.SDK_INT >= 36 && !compatForced(ctx)) live(ctx, channel, now, open, pause)?.let { return it }
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(ContextCompat.getColor(ctx, R.color.mx_accent))
            .setContentTitle(now.title)
            .setContentText(now.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Пауза", pause)
            .setProgress(1000, (now.value * 1000).roundToInt(), now.unknown)
        now.sub?.let { b.setSubText(it) }
        poster(ctx, now.poster)?.let { b.setLargeIcon(it) }
        return b.build()
    }

    /** Nothing in work right now: the downloads wait for the network, for Wi-Fi or for their turn. */
    private fun waiting(ctx: Context, channel: String, open: PendingIntent, pause: PendingIntent): Notification {
        val (rest, wifi) = MxStore.tx {
            val p = items.filter { it.pending }
            Pair(p.size, p.count { it.state == Q.WIFI })
        }
        return NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(ContextCompat.getColor(ctx, R.color.mx_accent))
            .setContentTitle(if (!MxNet.online) "Загрузки ждут сеть" else if (wifi > 0) "Загрузки ждут Wi‑Fi" else "Загрузки")
            .setContentText(if (rest > 0) "В очереди: $rest" else "Подготовка…")
            .setProgress(0, 0, rest > 0 && MxNet.online && wifi == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Пауза", pause)
            .build()
    }

    /** The download last shown in work: the paused notice names its season or film. */
    @Volatile
    private var lastKey: String? = null

    /** The one in work: downloading, else being prepared on the server. */
    private fun read(): Now? = MxStore.tx {
        val pend = items.filter { it.pending }
        val cur = pend.firstOrNull { it.state == Q.DOWNLOADING } ?: pend.firstOrNull { it.state == Q.SERVER } ?: return@tx null
        lastKey = cur.key
        describe(cur) { it.pending }
    }

    /**
     * [cur] and its season: the episodes of that season still to come ([left]) plus those that came since the earliest
     * of them was asked for (one batch, or batches added while it ran). Episodes downloaded long before are not part of it.
     */
    private fun MxStore.describe(cur: MxItem, left: (MxItem) -> Boolean): Now {
        val paused = cur.state == Q.PAUSED
        val episode = cur.kind == "episode"
        val unit = if (!episode) listOf(cur) else {
            val season = items.filter { it.group == cur.group && it.kind == "episode" && it.season == cur.season }
            val since = season.filter(left).minOfOrNull { it.added } ?: cur.added
            season.filter { left(it) || it.state == Q.DONE && it.doneAt >= since }.sortedBy { it.episode }
        }
        val n = unit.size
        val done = unit.count { it.state == Q.DONE }
        val value = unit.sumOf { if (it.state == Q.DONE) 1.0 else it.progress.coerceIn(0.0, 1.0) } / n
        val others = items.count { p -> left(p) && unit.none { it === p } }

        val title = if (episode && cur.season > 0) "${cur.title} · ${cur.season} сезон" else cur.title
        val what = if (episode && cur.episode > 0) "Серия ${cur.episode}" else null
        val text = if (paused) {
            listOfNotNull(
                "На паузе",
                what?.lowercase(),
                if (cur.progress > 0) "${pct(cur.progress)}%" else null,
            ).joinToString(" · ")
        } else if (cur.state == Q.DOWNLOADING) {
            val left = if (cur.speed > 0 && cur.total > cur.bytes) (cur.total - cur.bytes) / cur.speed else -1L
            listOfNotNull(
                what,
                "${pct(cur.progress)}%",
                if (cur.speed > 0) Mx.bytesText(cur.speed) + "/с" else null,
                if (!episode && left >= 0) "ещё " + Mx.timeText(left) else null,
            ).joinToString(" · ")
        } else {
            val p = pct(cur.srvProgress)
            listOfNotNull(
                what,
                "готовится на сервере" + (if (p > 0) " $p%" else ""),
                if (!episode && cur.srvEta > 0) "ещё " + Mx.timeText(cur.srvEta.toLong()) else null,
            ).joinToString(" · ").replaceFirstChar { it.uppercase() }
        }
        val sub = listOfNotNull(
            if (n > 1) "готово $done из $n" else null,
            if (others > 0) "ещё $others " + (if (paused) "на паузе" else "в очереди") else null,
        ).joinToString(" · ").ifEmpty { null }

        // the season's poster, else the series' or the film's
        val g = groups[cur.group]
        val link = (if (episode && cur.season > 0) g?.optJSONObject("seasons")?.optJSONObject(cur.season.toString())?.optStr("poster") else null)
            ?: g?.optStr("poster") ?: g?.optStr("backdrop") ?: cur.still
        val poster = link?.let { images[it] }?.let { File(img, it) }

        return Now(title, text, sub, n, value, value <= 0.0 && cur.state != Q.DOWNLOADING, poster)
    }

    /**
     * Left in the progress notice's place when the downloads are paused from it: the season or the film that was in
     * work, how far it got, and one tap to go on. No bar: a folded notification shows a bar in place of its text, and
     * "На паузе" is what it has to say. null when nothing is paused.
     */
    fun paused(ctx: Context, channel: String, open: PendingIntent, resume: PendingIntent): Notification? {
        val now = MxStore.tx {
            val left = items.filter { it.state == Q.PAUSED }
            val cur = left.firstOrNull { it.key == lastKey } ?: left.firstOrNull() ?: return@tx null
            describe(cur) { it.state == Q.PAUSED }
        } ?: return null
        val b = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(ContextCompat.getColor(ctx, R.color.mx_accent))
            .setContentTitle(now.title)
            .setContentText(now.text)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "Продолжить", resume)
        now.sub?.let { b.setSubText(it) }
        poster(ctx, now.poster)?.let { b.setLargeIcon(it) }
        return b.build()
    }

    private fun pct(x: Double): Int = (x * 100).toInt().coerceIn(0, 100)

    // ------------------------------------------------------------------------------------------------ Android 16+

    /**
     * Notification.ProgressStyle (API 36) through reflection: the app is built against an older SDK. Its segments are
     * the episodes; the parts of the bar after the progress are drawn faded. null when anything of it is missing.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun live(ctx: Context, channel: String, now: Now, open: PendingIntent, pause: PendingIntent): Notification? {
        val accent = ContextCompat.getColor(ctx, R.color.mx_accent)
        val style = try {
            val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
            val segClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
            val int = Int::class.javaPrimitiveType!!
            val bool = Boolean::class.javaPrimitiveType!!
            val newSeg = segClass.getConstructor(int)
            val color = segClass.getMethod("setColor", int)
            val segments = ArrayList<Any>()
            // equal parts, one per episode; a season longer than the limit gets a few episodes per part
            val per = (now.count + MAX_SEGMENTS - 1) / MAX_SEGMENTS
            var left = now.count
            while (left > 0) {
                val k = minOf(per, left)
                segments.add(color.invoke(newSeg.newInstance(k * PER_EPISODE), accent)!!)
                left -= k
            }
            val st = styleClass.getConstructor().newInstance()
            styleClass.getMethod("setProgressSegments", List::class.java).invoke(st, segments)
            styleClass.getMethod("setStyledByProgress", bool).invoke(st, true)
            if (now.unknown) styleClass.getMethod("setProgressIndeterminate", bool).invoke(st, true)
            else styleClass.getMethod("setProgress", int).invoke(st, (now.value * now.count * PER_EPISODE).roundToInt())
            st as Notification.Style
        } catch (e: Throwable) {
            return null
        }
        val b = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_mx_download)
            .setColor(accent)
            .setContentTitle(now.title)
            .setContentText(now.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .setStyle(style)
            .addAction(Notification.Action.Builder(null as Icon?, "Пауза", pause).build())
        now.sub?.let { b.setSubText(it) }
        poster(ctx, now.poster)?.let { b.setLargeIcon(Icon.createWithBitmap(it)) }
        // the chip in the status bar: how much of the season or the film is here
        if (!now.unknown) call(b, "setShortCriticalText", String::class.java, "${now.percent}%")
        // a Live Update: asked for by this flag (API 36.1 has a setter for it; on 36.0 nothing reads it)
        call(b, "setRequestPromotedOngoing", Boolean::class.javaPrimitiveType!!, true)
        b.addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
        return b.build()
    }

    private fun call(b: Notification.Builder, name: String, type: Class<*>, value: Any) {
        try {
            Notification.Builder::class.java.getMethod(name, type).invoke(b, value)
        } catch (_: Throwable) {
        }
    }

    /** Debug builds only: the file files/mx-note-compat shows the older notification on a new Android (to test it). */
    private fun compatForced(ctx: Context): Boolean = BuildConfig.DEBUG && File(ctx.filesDir, "mx-note-compat").exists()

    // ------------------------------------------------------------------------------------------------ the poster

    private var iconKey: String? = null
    private var iconBitmap: Bitmap? = null

    /** The poster of a download (its season's, else its series' or film's) for a notification, or null. */
    fun posterOf(ctx: Context, it: MxItem): Bitmap? {
        val file = MxStore.tx {
            val g = groups[it.group]
            val link = (if (it.kind == "episode" && it.season > 0) g?.optJSONObject("seasons")?.optJSONObject(it.season.toString())?.optStr("poster") else null)
                ?: g?.optStr("poster") ?: g?.optStr("backdrop") ?: it.still
            link?.let { l -> images[l] }?.let { n -> File(img, n) }
        }
        return poster(ctx, file)
    }

    /**
     * A square of the picture (posters are tall: a bit above the middle, where the faces are), small enough for the
     * notification. The last one is kept: the progress notification is built every second.
     */
    @Synchronized
    private fun poster(ctx: Context, file: File?): Bitmap? {
        if (file == null || !file.isFile) return null
        val key = file.path + ":" + file.length()
        if (key == iconKey) return iconBitmap
        val px = (64 * ctx.resources.displayMetrics.density).toInt().coerceIn(96, 256)
        val bmp = try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, o)
            var sample = 1
            while (minOf(o.outWidth, o.outHeight) / (sample * 2) >= px) sample *= 2
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.let { full ->
                val side = minOf(full.width, full.height)
                val x = (full.width - side) / 2
                val y = ((full.height - side) * 0.3).toInt()
                val square = Bitmap.createBitmap(full, x, y, side, side)
                Bitmap.createScaledBitmap(square, px, px, true)
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
        iconKey = key
        iconBitmap = bmp
        return bmp
    }
}
