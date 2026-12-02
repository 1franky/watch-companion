package mx.watchcompanion.watch.guardian

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.clearPassiveListenerService
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import androidx.health.services.client.setPassiveListenerService
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import mx.watchcompanion.core.communication.GuardianCommandResult.Outcome
import mx.watchcompanion.watch.MainActivity
import mx.watchcompanion.watch.R
import mx.watchcompanion.watch.WatchCompanionApp

/** Opción y estado del episodio en el archivo de Guardian; no son datos de salud, solo una preferencia y horas. */
class SharedPreferencesSleepLockStore(context: Context) : SleepLockStore {
    private val prefs = context.getSharedPreferences("guardian", Context.MODE_PRIVATE)

    override var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    override var asleepSince: Long?
        get() = prefs.getLong(KEY_SINCE, 0).takeIf { it > 0 }
        set(value) = prefs.edit { putLong(KEY_SINCE, value ?: 0) }

    override var lastChangeAt: Long
        get() = prefs.getLong(KEY_LAST, 0)
        set(value) = prefs.edit { putLong(KEY_LAST, value) }

    override var retryPending: Boolean
        get() = prefs.getBoolean(KEY_RETRY, false)
        set(value) = prefs.edit { putBoolean(KEY_RETRY, value) }

    private companion object {
        const val KEY_ENABLED = "bloqueo_al_dormir"
        const val KEY_SINCE = "dormido_desde"
        const val KEY_LAST = "sueno_ultimo_cambio"
        const val KEY_RETRY = "sueno_reintento"
    }
}

/**
 * Registro del listener pasivo de Health Services (lo probó WC-46). Health Services admite uno por app. Sin el permiso
 * `ACTIVITY_RECOGNITION` o sin Health Services, no hace nada: la opción queda encendida pero sin señal.
 */
class HealthServicesSleepSignal(private val context: Context) : SleepSignal {
    private val client get() = HealthServices.getClient(context).passiveMonitoringClient

    override suspend fun start() = guarded {
        if (context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return@guarded
        val config = PassiveListenerConfig.builder().setShouldUserActivityInfoBeRequested(true).build()
        client.setPassiveListenerService(SleepLockService::class.java, config)
    }

    override suspend fun stop() = guarded { client.clearPassiveListenerService() }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Sin Health Services (pruebas con Robolectric, emulador sin él): la política sigue, sin señal.
        }
    }
}

/**
 * Recibe los cambios de estado. No bloquea aquí: el sistema puede cerrar el proceso al volver de la llamada, y la
 * respuesta del teléfono tarda hasta ~35 s. Lo pasa a WorkManager, que mantiene el proceso mientras espera y respeta
 * el orden de llegada.
 */
class SleepLockService : PassiveListenerService() {
    override fun onUserActivityInfoReceived(info: UserActivityInfo) {
        val state = if (info.userActivityState == UserActivityState.USER_ACTIVITY_ASLEEP) UserState.ASLEEP else UserState.AWAKE
        SleepStateWorker.enqueue(this, state, info.stateChangeTime.toEpochMilli())
    }

    override fun onPermissionLost() {
        SleepStateWorker.enqueuePermissionLost(this)
    }
}

/** Aplica la política fuera del servicio; en serie, para que «dormido» y «despierto» no se crucen. */
class SleepStateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sleepLock = (applicationContext as WatchCompanionApp).sleepLock
        when (inputData.getString(KEY_ACTION)) {
            ACTION_STATE -> {
                val state = UserState.valueOf(inputData.getString(KEY_STATE) ?: return Result.success())
                sleepLock.onUserState(state, inputData.getLong(KEY_AT, 0))
            }
            ACTION_PERMISSION_LOST -> sleepLock.setEnabled(false)
            ACTION_SYNC -> sleepLock.sync()
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "bloqueo-al-dormir"
        private const val KEY_ACTION = "accion"
        private const val KEY_STATE = "estado"
        private const val KEY_AT = "cambio"
        private const val ACTION_STATE = "estado"
        private const val ACTION_PERMISSION_LOST = "permiso"
        private const val ACTION_SYNC = "registrar"

        fun enqueue(context: Context, state: UserState, changedAt: Long) =
            enqueue(context, workDataOf(KEY_ACTION to ACTION_STATE, KEY_STATE to state.name, KEY_AT to changedAt))

        fun enqueuePermissionLost(context: Context) = enqueue(context, workDataOf(KEY_ACTION to ACTION_PERMISSION_LOST))

        fun enqueueSync(context: Context) = enqueue(context, workDataOf(KEY_ACTION to ACTION_SYNC))

        private fun enqueue(context: Context, data: Data) {
            val request = OneTimeWorkRequestBuilder<SleepStateWorker>()
                .setInputData(data)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

/** Health Services no conserva el listener tras reiniciar el reloj: se vuelve a registrar si la opción sigue encendida. */
class SleepLockBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) SleepStateWorker.enqueueSync(context)
    }
}

/**
 * Resultado del bloqueo por sueño en el reloj: una notificación **sin sonido ni vibración**, para no despertar. Solo si
 * hay permiso de notificaciones; el historial lo guarda de todos modos.
 */
class SleepLockNotifier(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun notify(state: PhoneLockState.Done, zoneId: ZoneId = ZoneId.systemDefault()) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.sleep_lock_channel), NotificationManager.IMPORTANCE_LOW)
                .apply {
                    enableVibration(false)
                    setSound(null, null)
                },
        )
        val time = TIME.format(Instant.ofEpochMilli(state.at).atZone(zoneId))
        val text = when (state.result.outcome) {
            Outcome.LOCKED -> context.getString(R.string.sleep_lock_done, time)
            Outcome.EXPIRED -> context.getString(R.string.sleep_lock_unconfirmed)
            else -> context.getString(R.string.sleep_lock_failed, state.result.errorCode ?: state.result.outcome.name)
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(context.getString(R.string.sleep_lock_title))
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "guardian-sueno"
        const val NOTIFICATION_ID = 67
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}
