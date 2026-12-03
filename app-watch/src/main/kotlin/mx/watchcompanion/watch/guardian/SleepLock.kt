package mx.watchcompanion.watch.guardian

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mx.watchcompanion.core.communication.GuardianCommandResult

/** Lo que se guarda entre procesos; en la app, `SharedPreferences` (una preferencia y marcas de tiempo). */
interface SleepLockStore {
    var enabled: Boolean

    /** Desde cuándo duerme según Health Services, o `null` si el último estado no fue «dormido». */
    var asleepSince: Long?

    /** Hora del último cambio de estado aceptado; los anteriores llegan fuera de orden y se ignoran. */
    var lastChangeAt: Long

    /** El bloqueo de este episodio no salió porque no estaba el teléfono: se reintenta una vez al volver. */
    var retryPending: Boolean
}

/** Escucha la señal de sueño del reloj (Health Services); [start] y [stop] son idempotentes. */
interface SleepSignal {
    suspend fun start()

    suspend fun stop()
}

/** Estado del usuario según Health Services, reducido a lo que importa aquí. */
enum class UserState { ASLEEP, AWAKE }

/**
 * Bloqueo del teléfono al dormir (WC-67, 04 §4). Decisión del usuario (2 dic 2026): **bloquea sin preguntar**, aunque
 * el teléfono se esté usando. La señal llega tarde (~16 min) y sin confianza; se acepta a sabiendas.
 *
 * - Un bloqueo por episodio: un «dormido» repetido sin despertar en medio no manda otra orden.
 * - No bloquea con una actividad en curso ([exercising]); lo anota en el historial.
 * - Sin teléfono al alcance reintenta **una vez** cuando vuelve, si sigue dormido.
 * - Solo actúa con la opción encendida y Guardian activo.
 *
 * @param lock pide el bloqueo y devuelve el resultado, o `null` si ya había uno en curso.
 */
class SleepLock(
    private val store: SleepLockStore,
    private val signal: SleepSignal,
    private val guardianEnabled: () -> Boolean,
    private val exercising: () -> Boolean,
    private val lock: suspend () -> GuardianCommandResult?,
    private val record: suspend (GuardianEvent) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val _enabled = MutableStateFlow(store.enabled)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val active get() = store.enabled && guardianEnabled()

    /** Enciende o apaga la opción; con ella se registra o se quita el listener de Health Services. */
    suspend fun setEnabled(on: Boolean) {
        mutex.withLock {
            store.enabled = on
            _enabled.value = on
            if (!on) resetEpisode()
        }
        sync()
    }

    /** Deja el listener como debe estar (al arrancar el reloj, al activar o desactivar Guardian). */
    suspend fun sync() {
        if (active) signal.start() else signal.stop()
    }

    /** Un cambio de estado de Health Services; [changedAt] es cuándo ocurrió, no cuándo llegó. */
    suspend fun onUserState(state: UserState, changedAt: Long) {
        val shouldLock = mutex.withLock {
            if (changedAt < store.lastChangeAt) return
            store.lastChangeAt = changedAt
            if (state != UserState.ASLEEP) {
                resetEpisode()
                return
            }
            // Mismo episodio: Health Services puede repetir «dormido» sin un despertar en medio.
            if (store.asleepSince != null) return
            store.asleepSince = changedAt
            if (!active) return
            if (exercising()) {
                record(GuardianEvent(clock(), GuardianEvent.Kind.SLEEP_LOCK, code = SKIPPED_EXERCISE))
                return
            }
            true
        }
        if (shouldLock) requestLock()
    }

    /** El teléfono volvió a estar cerca: reintento pendiente de este episodio. */
    suspend fun onPhoneBack() {
        val shouldRetry = mutex.withLock {
            val retry = store.retryPending && store.asleepSince != null && active && !exercising()
            store.retryPending = false
            retry
        }
        if (shouldRetry) requestLock(retry = false)
    }

    private suspend fun requestLock(retry: Boolean = true) {
        val result = lock() ?: return
        if (retry && result.errorCode == PhoneLock.NO_PHONE) {
            mutex.withLock { if (store.asleepSince != null) store.retryPending = true }
        }
    }

    private fun resetEpisode() {
        store.asleepSince = null
        store.retryPending = false
    }

    companion object {
        /** No se mandó la orden: había una actividad en curso. */
        const val SKIPPED_EXERCISE = "EXERCISE"
    }
}
