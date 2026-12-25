package com.eazaz.ezplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import java.util.concurrent.Executors

/** Long work, such as locking a big movie. It goes on when the user leaves the app. */
object Jobs {
    class Job(val verb: String, val list: List<Video>, val action: (Video, (Float) -> Unit) -> Unit) {
        @Volatile var at = 0
        @Volatile var progress = 0f
        @Volatile var cancel = false
        val current: Video? get() = list.getOrNull(at)
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val waiting = ArrayList<Job>()
    @Volatile var now: Job? = null
        private set
    val listeners = LinkedHashSet<() -> Unit>()
    var onFinish: ((String?) -> Unit)? = null

    val busy: Boolean get() = synchronized(waiting) { waiting.isNotEmpty() }

    private var posted = false
    private fun tell() {
        if (posted) return
        posted = true
        ui.postDelayed({
            posted = false
            for (l in listeners.toList()) l()
            WorkService.live?.update()
        }, 120)
    }

    fun start(job: Job) {
        synchronized(waiting) { waiting.add(job) }
        runCatching { app.startForegroundService(Intent(app, WorkService::class.java)) }
        worker.execute {
            now = job
            var error: String? = null
            for (i in job.list.indices) {
                if (job.cancel) break
                job.at = i
                job.progress = 0f
                ui.post { tell() }
                try {
                    job.action(job.list[i]) { p ->
                        if (job.cancel) throw Cancelled()
                        job.progress = p
                        ui.post { tell() }
                    }
                } catch (_: Cancelled) {
                    break
                } catch (e: Exception) {
                    error = e.message ?: "Something went wrong"
                }
            }
            now = null
            synchronized(waiting) { waiting.remove(job) }
            ui.post {
                tell()
                onFinish?.invoke(error)
                if (!busy) WorkService.live?.stop()
            }
        }
    }
}

class WorkService : Service() {
    companion object {
        var live: WorkService? = null
    }

    override fun onBind(i: Intent?): IBinder? = null

    private fun note(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val p = ((Jobs.now?.progress ?: 0f) * 100).toInt()
        // No file names here: the notification shade is not private.
        return Notification.Builder(this, "work").setSmallIcon(R.drawable.ic_play).setContentTitle("EZ Player")
            .setContentText("Working, $p%").setProgress(100, p, false).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).build()
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("work", "Background work", NotificationManager.IMPORTANCE_LOW))
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, note())
        live = this
        if (!Jobs.busy) stop()
        return START_NOT_STICKY
    }

    fun update() = getSystemService(NotificationManager::class.java).notify(1, note())

    fun stop() {
        live = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        live = null
        super.onDestroy()
    }
}
