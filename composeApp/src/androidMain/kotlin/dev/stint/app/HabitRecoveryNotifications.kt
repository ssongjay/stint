package dev.stint.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionSettings
import dev.stint.shared.HabitRecoveryCandidate
import dev.stint.shared.HabitRecoveryResponse
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

internal class HabitRecoveryStore(context: Context) {
    private val preferences: SharedPreferences = context.getSharedPreferences(
        HABIT_RECOVERY_PREFERENCES,
        Context.MODE_PRIVATE,
    )

    fun enabled(): Boolean = preferences.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_ENABLED, enabled).commit()) {
            "Unable to save habit recovery setting"
        }
    }

    fun delivered(identity: String, habitId: String): String? = synchronized(STORE_LOCK) {
        preferences.getString(deliveredKey(identity, habitId), null)
    }

    fun markDelivered(identity: String, candidate: HabitRecoveryCandidate) = synchronized(STORE_LOCK) {
        preferences.edit()
            .putString(deliveredKey(identity, candidate.habitId), candidate.recoveryKey)
            .putStringSet(activeKey(identity), activeHabitIds(identity) + candidate.habitId)
            .putStringSet(KEY_ACTIVE_IDENTITIES, activeIdentities() + identity)
            .commit()
    }

    fun activeIdentities(): Set<String> = synchronized(STORE_LOCK) {
        preferences.getStringSet(KEY_ACTIVE_IDENTITIES, emptySet()).orEmpty().toSet()
    }

    fun activeHabitIds(identity: String): Set<String> = synchronized(STORE_LOCK) {
        preferences.getStringSet(activeKey(identity), emptySet()).orEmpty().toSet()
    }

    fun markInactive(identity: String, habitId: String) = synchronized(STORE_LOCK) {
        val remaining = activeHabitIds(identity) - habitId
        val editor = preferences.edit().putStringSet(activeKey(identity), remaining)
        if (remaining.isEmpty()) {
            editor.putStringSet(KEY_ACTIVE_IDENTITIES, activeIdentities() - identity)
        }
        editor.commit()
    }

    private fun deliveredKey(identity: String, habitId: String) = "delivered-$identity-$habitId"
    private fun activeKey(identity: String) = "active-$identity"

    private companion object {
        val STORE_LOCK = Any()
    }
}

internal class HabitRecoveryCoordinator(context: Context) {
    private val appContext = context.applicationContext
    private val store = HabitRecoveryStore(appContext)

    fun update(state: ClientState) {
        val identity = state.settings.completionIdentityHash()
        store.activeIdentities().filterNot { it == identity }.forEach { oldIdentity ->
            store.activeHabitIds(oldIdentity).forEach { habitId ->
                cancelHabitRecoveryNotification(appContext, habitId)
                store.markInactive(oldIdentity, habitId)
            }
        }
        state.habits.dashboard?.let { dashboard ->
            val rows = dashboard.rows.associateBy { it.habit.id }
            store.activeHabitIds(identity).forEach { habitId ->
                val row = rows[habitId]
                if (row == null || row.habit.archived || row.completion != null) {
                    cancelHabitRecoveryNotification(appContext, habitId)
                    store.markInactive(identity, habitId)
                }
            }
        }
        reconcileHabitRecoverySchedule(appContext)
    }
}

internal fun reconcileHabitRecoverySchedule(
    context: Context,
    nowEpochMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
) {
    val store = HabitRecoveryStore(context)
    if (!store.enabled() || !canPostHabitRecoveryNotifications(context)) {
        cancelHabitRecoveryJob(context)
        if (!store.enabled()) cancelAllHabitRecoveryNotifications(context, store)
        return
    }
    val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
    val currentIdentity = AndroidLocalStore(context).loadSettings().completionIdentityHash()
    val pendingJobs = listOfNotNull(
        scheduler.getPendingJob(HABIT_RECOVERY_JOB_ID),
        scheduler.getPendingJob(HABIT_RECOVERY_JOB_ID_ALTERNATE),
    )
    if (pendingJobs.any { it.extras.getString(EXTRA_CONNECTION_IDENTITY) == currentIdentity }) return
    pendingJobs.forEach { scheduler.cancel(it.id) }
    scheduleHabitRecoveryJob(context, nextHabitRecoverySchedule(nowEpochMs, zoneId), nowEpochMs)
}

internal fun scheduleHabitRecoveryJob(
    context: Context,
    schedule: HabitRecoverySchedule,
    nowEpochMs: Long = System.currentTimeMillis(),
    jobId: Int = HABIT_RECOVERY_JOB_ID,
): Boolean {
    val identity = AndroidLocalStore(context).loadSettings().completionIdentityHash()
    val extras = PersistableBundle().apply {
        putString(EXTRA_ELIGIBLE_DATE, schedule.eligibleDate)
        putString(EXTRA_CONNECTION_IDENTITY, identity)
    }
    val job = JobInfo.Builder(
        jobId,
        ComponentName(context, HabitRecoveryJobService::class.java),
    )
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPersisted(true)
        .setMinimumLatency((schedule.triggerAtEpochMs - nowEpochMs).coerceAtLeast(1L))
        .setExtras(extras)
        .build()
    return (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).schedule(job) ==
        JobScheduler.RESULT_SUCCESS
}

internal fun cancelHabitRecoveryJob(context: Context) {
    (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).run {
        cancel(HABIT_RECOVERY_JOB_ID)
        cancel(HABIT_RECOVERY_JOB_ID_ALTERNATE)
    }
}

class HabitRecoveryJobService : JobService() {
    private val runningJob = AtomicReference<ActiveRun?>()

    override fun onStartJob(params: JobParameters): Boolean {
        val nextJobId = if (params.jobId == HABIT_RECOVERY_JOB_ID) {
            HABIT_RECOVERY_JOB_ID_ALTERNATE
        } else {
            HABIT_RECOVERY_JOB_ID
        }
        val run = ActiveRun(params)
        val job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
            try {
                val network = if (Build.VERSION.SDK_INT >= 28) params.network else null
                val expectedIdentity = params.extras.getString(EXTRA_CONNECTION_IDENTITY)
                val result = fetchAndPostHabitRecoveries(applicationContext, network, expectedIdentity)
                currentCoroutineContext().ensureActive()
                if (!isCurrentHabitRecoveryIdentity(applicationContext, expectedIdentity)) return@launch
                when (result) {
                    is HabitRecoveryJobResult.Success -> {
                        val now = System.currentTimeMillis()
                        val next = nextHabitRecoverySchedule(
                            now,
                            ZoneId.systemDefault(),
                            result.nextCheckAtEpochMs,
                        )
                        scheduleHabitRecoveryJob(applicationContext, next, now, nextJobId)
                    }
                    HabitRecoveryJobResult.Retry -> {
                        val now = System.currentTimeMillis()
                        habitRecoveryRetrySchedule(now, ZoneId.systemDefault())?.let {
                            scheduleHabitRecoveryJob(applicationContext, it, now, nextJobId)
                        } ?: scheduleHabitRecoveryJob(
                            applicationContext,
                            nextHabitRecoverySchedule(now, ZoneId.systemDefault()),
                            now,
                            nextJobId,
                        )
                    }
                    HabitRecoveryJobResult.Stop -> Unit
                }
            } catch (_: CancellationException) {
                return@launch
            } finally {
                runningJob.compareAndSet(run, null)
                if (!run.stopped.get()) jobFinished(params, false)
            }
        }
        run.job = job
        runningJob.set(run)
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJob.get()?.takeIf { it.params.jobId == params.jobId }?.let { run ->
            run.stopped.set(true)
            run.job?.cancel()
            runningJob.compareAndSet(run, null)
        }
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val requestedDate = params.extras.getString(EXTRA_ELIGIBLE_DATE)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        val settings = AndroidLocalStore(this).loadSettings()
        val requestedIdentity = params.extras.getString(EXTRA_CONNECTION_IDENTITY)
        if (HabitRecoveryStore(this).enabled() && requestedDate == today &&
            requestedIdentity == settings.completionIdentityHash()
        ) {
            val nextJobId = if (params.jobId == HABIT_RECOVERY_JOB_ID) {
                HABIT_RECOVERY_JOB_ID_ALTERNATE
            } else {
                HABIT_RECOVERY_JOB_ID
            }
            habitRecoveryRetrySchedule(now, zone)?.let {
                scheduleHabitRecoveryJob(this, it, now, nextJobId)
            }
        }
        return false
    }

    private class ActiveRun(val params: JobParameters) {
        val stopped = AtomicBoolean(false)
        var job: Job? = null
    }
}

class HabitRecoveryRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESCHEDULE_ACTIONS) return
        cancelHabitRecoveryJob(context)
        reconcileHabitRecoverySchedule(context)
    }

    private companion object {
        val RESCHEDULE_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
        )
    }
}

private sealed interface HabitRecoveryJobResult {
    data class Success(val nextCheckAtEpochMs: Long?) : HabitRecoveryJobResult
    data object Retry : HabitRecoveryJobResult
    data object Stop : HabitRecoveryJobResult
}

private suspend fun fetchAndPostHabitRecoveries(
    context: Context,
    network: Network?,
    expectedIdentity: String?,
): HabitRecoveryJobResult {
    val store = HabitRecoveryStore(context)
    if (!store.enabled() || !canPostHabitRecoveryNotifications(context)) return HabitRecoveryJobResult.Stop
    val settings = AndroidLocalStore(context).loadSettings()
    if (!settings.isReadyForHabitRecovery() || settings.completionIdentityHash() != expectedIdentity) {
        return HabitRecoveryJobResult.Stop
    }
    val identity = settings.completionIdentityHash()
    val zone = ZoneId.systemDefault()
    val now = System.currentTimeMillis()
    val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
    val response = try {
        requestHabitRecoveries(settings, date, zone.id, network)
    } catch (_: IOException) {
        return HabitRecoveryJobResult.Retry
    }
    currentCoroutineContext().ensureActive()
    if (!isCurrentHabitRecoveryIdentity(context, expectedIdentity)) return HabitRecoveryJobResult.Stop
    if (response == null) return HabitRecoveryJobResult.Success(null)

    response.candidates.forEach { candidate ->
        currentCoroutineContext().ensureActive()
        val latestSettings = AndroidLocalStore(context).loadSettings()
        val alreadyDelivered = store.delivered(identity, candidate.habitId) == candidate.recoveryKey
        if (!shouldDeliverHabitRecovery(
                nowEpochMs = System.currentTimeMillis(),
                expiresAtEpochMs = candidate.expiresAtEpochMs,
                enabled = store.enabled() && latestSettings.completionIdentityHash() == identity,
                notificationsAllowed = canPostHabitRecoveryNotifications(context),
                alreadyDelivered = alreadyDelivered,
            )
        ) return@forEach
        postHabitRecoveryNotification(context, candidate, System.currentTimeMillis())
        store.markDelivered(identity, candidate)
    }
    return HabitRecoveryJobResult.Success(response.nextCheckAtEpochMs)
}

private fun requestHabitRecoveries(
    settings: ConnectionSettings,
    date: String,
    zoneId: String,
    network: Network?,
): HabitRecoveryResponse? {
    val encodedZone = URLEncoder.encode(zoneId, StandardCharsets.UTF_8.toString())
    val url = URL("${settings.baseUrl}/v1/habits/recovery?date=$date&zone=$encodedZone")
    val connection = ((if (Build.VERSION.SDK_INT >= 28 && network != null) {
        network.openConnection(url)
    } else {
        url.openConnection()
    }) as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 7_000
        readTimeout = 10_000
        instanceFollowRedirects = false
        setRequestProperty("Authorization", "Bearer ${settings.token}")
        setRequestProperty("X-Device-Id", settings.deviceId)
        setRequestProperty("X-Device-Name", URLEncoder.encode(settings.deviceName, StandardCharsets.UTF_8.toString()))
    }
    return try {
        when (habitRecoveryHttpDisposition(connection.responseCode)) {
            HabitRecoveryHttpDisposition.RESPONSE -> connection.inputStream.bufferedReader().use { reader ->
                runCatching {
                    HABIT_RECOVERY_JSON.decodeFromString<HabitRecoveryResponse>(reader.readText())
                }.getOrElse { throw IOException("Invalid habit recovery response", it) }
            }
            HabitRecoveryHttpDisposition.RETRY_TODAY ->
                throw IOException("Habit recovery server error ${connection.responseCode}")
            HabitRecoveryHttpDisposition.NEXT_DAY -> null
        }
    } finally {
        connection.disconnect()
    }
}

internal fun canPostHabitRecoveryNotifications(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    ensureHabitRecoveryChannel(manager)
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(HABIT_RECOVERY_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
}

internal fun ensureHabitRecoveryChannel(manager: NotificationManager) {
    manager.createNotificationChannel(
        NotificationChannel(
            HABIT_RECOVERY_CHANNEL_ID,
            "습관 다시 시작",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "놓친 습관을 작은 행동으로 다시 시작할 수 있게 알려줍니다."
            setShowBadge(true)
        },
    )
}

private fun postHabitRecoveryNotification(
    context: Context,
    candidate: HabitRecoveryCandidate,
    nowEpochMs: Long,
) {
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    ensureHabitRecoveryChannel(manager)
    val (title, body) = habitRecoveryNotificationText(candidate.habitName, candidate.tinyAction)
    val openHabit = PendingIntent.getActivity(
        context,
        habitRecoveryPendingIntentRequestCode(candidate.habitId),
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_HABIT)
            .setData(Uri.parse("stint://habit/${Uri.encode(candidate.habitId)}"))
            .putExtra(EXTRA_HABIT_ID, candidate.habitId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val notification = Notification.Builder(context, HABIT_RECOVERY_CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stint_notification)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setCategory(Notification.CATEGORY_REMINDER)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setOnlyAlertOnce(true)
        .setTimeoutAfter((candidate.expiresAtEpochMs - nowEpochMs).coerceAtLeast(1L))
        .setAutoCancel(true)
        .setContentIntent(openHabit)
        .build()
    manager.notify(candidate.habitId, HABIT_RECOVERY_NOTIFICATION_ID, notification)
}

internal fun cancelHabitRecoveryNotification(context: Context, habitId: String) {
    (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        .cancel(habitId, HABIT_RECOVERY_NOTIFICATION_ID)
}

private fun cancelAllHabitRecoveryNotifications(context: Context, store: HabitRecoveryStore) {
    store.activeIdentities().forEach { identity ->
        store.activeHabitIds(identity).forEach { habitId ->
            cancelHabitRecoveryNotification(context, habitId)
            store.markInactive(identity, habitId)
        }
    }
}

internal fun habitRecoveryPendingIntentRequestCode(habitId: String): Int = habitId.hashCode()

private fun ConnectionSettings.isReadyForHabitRecovery(): Boolean =
    baseUrl.isNotBlank() && token.isNotBlank() && deviceId.isNotBlank()

private fun isCurrentHabitRecoveryIdentity(context: Context, expectedIdentity: String?): Boolean {
    val store = HabitRecoveryStore(context)
    if (!store.enabled() || !canPostHabitRecoveryNotifications(context)) return false
    val settings = AndroidLocalStore(context).loadSettings()
    return settings.isReadyForHabitRecovery() && settings.completionIdentityHash() == expectedIdentity
}

private val HABIT_RECOVERY_JSON = Json { ignoreUnknownKeys = true }

internal const val ACTION_OPEN_HABIT = "dev.stint.app.OPEN_HABIT"
internal const val EXTRA_HABIT_ID = "dev.stint.app.extra.HABIT_ID"
internal const val HABIT_RECOVERY_CHANNEL_ID = "habit-recovery-v1"
internal const val HABIT_RECOVERY_JOB_ID = 12_110
internal const val HABIT_RECOVERY_JOB_ID_ALTERNATE = 12_111
internal const val HABIT_RECOVERY_NOTIFICATION_ID = 13_000
private const val HABIT_RECOVERY_PREFERENCES = "stint-habit-recovery"
private const val KEY_ENABLED = "enabled"
private const val KEY_ACTIVE_IDENTITIES = "active-identities"
private const val EXTRA_ELIGIBLE_DATE = "eligible-date"
private const val EXTRA_CONNECTION_IDENTITY = "connection-identity"
