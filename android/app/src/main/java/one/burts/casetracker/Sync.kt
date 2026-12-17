package one.burts.casetracker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

const val CHANNEL = "deadlines"

/**
 * Runs every few hours: pulls the latest data if the server is reachable, then
 * checks deadlines from the local copy, so alerts still fire with no signal.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = Store(applicationContext)
        if (store.token != null) {
            try {
                store.saveCache(store.api().all())
            } catch (e: Exception) {
                // offline or signed out: carry on with the cached copy
            }
        }
        store.loadCache()?.let { Alerts.check(applicationContext, store, it) }
        Result.success()
    }

    companion object {
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(3, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

object Alerts {
    /** Alert when an item first comes within each of these many days, and once when overdue. */
    private val levels = listOf(30L, 14L, 7L, 3L, 1L, 0L, -1L)

    fun createChannel(ctx: Context) {
        val ch = NotificationChannel(CHANNEL, "Deadlines", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Reminders for deadlines and dated to-dos"
        }
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun level(days: Long): Long? = levels.filter { days <= it }.minOrNull()

    fun check(ctx: Context, store: Store, data: AllData) {
        val sent = store.notified.toMutableSet()
        val firstRun = sent.isEmpty()
        val due = mutableListOf<Pair<Item, Long>>()
        for (item in data.upcoming(30)) {
            val lvl = level(daysUntil(item.date)) ?: continue
            val key = "${item.key}:$lvl"
            if (key in sent) continue
            sent += key
            // On the very first run only alert for things due within a week, so it doesn't flood.
            if (firstRun && lvl > 7) continue
            due += item to lvl
        }
        store.notified = sent
        due.forEach { (item, _) -> notify(ctx, data, item) }
    }

    fun notify(ctx: Context, data: AllData, item: Item) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val n = daysUntil(item.date)
        val head = when {
            n < 0 -> "Overdue"
            n == 0L -> "Due today"
            n == 1L -> "Due tomorrow"
            else -> "Due in $n days"
        }
        val kind = if (item is Item.T) "To-do" else "Deadline"
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val body = "${data.caseName(item.caseId)} · $kind · ${ord(item.date, day = true)}"
        val note = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("$head: ${item.label}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(item.key.hashCode(), note)
        } catch (e: SecurityException) {
            // permission withdrawn
        }
    }
}
