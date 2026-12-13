package io.github.shadihijazi.transcripts

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.thread

object Runner {
    data class State(
        val running: Boolean = false,
        val jobId: String? = null,
        val lines: List<String> = emptyList(),
        val done: Int = 0,
        val total: Int = 0,
        val outcome: String? = null,
    )

    val state = MutableStateFlow(State())

    fun start(context: Context, job: Job) {
        val intent = Intent(context, JobService::class.java).putExtra("job", job.id)
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        context.startService(Intent(context, JobService::class.java).setAction(JobService.STOP))
    }
}

/** Runs one job at a time in the foreground so long playlists keep going with the screen off. */
class JobService : Service() {
    companion object {
        const val STOP = "stop"
        private const val CHANNEL = "jobs"
        private const val NOTIFICATION = 1
    }

    private val progress = Regex("""^\s*\[(\d+)/(\d+)]""")
    private var lastNotified = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (Runner.state.value.running) python(this).getModule("bridge").callAttr("cancel")
            return START_NOT_STICKY
        }
        val job = intent?.getStringExtra("job")?.let { Jobs.get(this, it) }
        if (job == null || Runner.state.value.running) return START_NOT_STICKY

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_jobs), NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(
            this, NOTIFICATION, notification(getString(R.string.starting), 0, 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        Runner.state.value = Runner.State(running = true, jobId = job.id)

        thread(name = "transcripts") {
            val listener = Listener()
            val outcome = runCatching {
                python(this).getModule("bridge")
                    .callAttr("run", job.url, job.csv.absolutePath, job.languages, listener).toString()
            }.getOrElse { listener.onLine("Error: ${it.message}"); "error" }
            Runner.state.update { it.copy(running = false, outcome = outcome) }
            manager.notify(NOTIFICATION + 1, notification(getString(R.string.finished, Jobs.summarise(job).title), 0, 0, finished = true))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Called from Python with each line the core prints. */
    inner class Listener {
        @Suppress("unused")
        fun onLine(line: String) {
            Runner.state.update { s ->
                val m = progress.find(line)
                s.copy(
                    lines = (s.lines + line).takeLast(300),
                    done = m?.groupValues?.get(1)?.toInt() ?: s.done,
                    total = m?.groupValues?.get(2)?.toInt() ?: s.total,
                )
            }
            val now = System.currentTimeMillis()
            if (now - lastNotified > 1000) {
                lastNotified = now
                val s = Runner.state.value
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(line.trim(), s.done, s.total))
            }
        }
    }

    private fun notification(text: String, current: Int, total: Int, finished: Boolean = false) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(if (finished) R.string.app_name else R.string.working))
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            )
            .apply {
                if (!finished) {
                    setOngoing(true)
                    setProgress(total, current, total == 0)
                    addAction(0, getString(R.string.stop), PendingIntent.getService(
                        this@JobService, 1, Intent(this@JobService, JobService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
                    ))
                } else setAutoCancel(true)
            }
            .build()
}
