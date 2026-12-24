package il.botdeck.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class AndroidScheduleWake(context: Context) : ScheduleWake {
    private val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private val component = ComponentName(context, ScheduledDeliveryService::class.java)

    override fun register(job: Int, id: String, delay: Long): Boolean {
        val spec = JobInfo.Builder(job, component)
            .setExtras(PersistableBundle().apply { putString("id", id) })
            .setMinimumLatency(delay)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        return scheduler.schedule(spec) == JobScheduler.RESULT_SUCCESS
    }

    override fun cancel(job: Int) = scheduler.cancel(job)

    override fun registered(job: Int, id: String): Boolean =
        scheduler.getPendingJob(job)?.extras?.getString("id") == id
}

class ScheduledDeliveryService : JobService() {
    private val running = mutableMapOf<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("id") ?: return false
        val stop = AtomicBoolean()
        running.put(params.jobId, stop)?.set(true)
        thread(name = "BotDeck scheduled text") {
            var retryUnclaimed = false
            try {
                retryUnclaimed = (application as BotDeckApp).schedules.deliver(id, stop::get)
            } catch (_: Exception) {
                // Never log request data. A failed read/claim cannot authorize a write.
            } finally {
                mainExecutorCompat.post {
                    if (running.remove(params.jobId, stop)) jobFinished(params, retryUnclaimed)
                }
            }
        }
        return true
    }

    private val mainExecutorCompat = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.set(true)
        // The OS may redeliver a stopped job. Only a still unclaimed, on-time row can proceed.
        return true
    }
}
