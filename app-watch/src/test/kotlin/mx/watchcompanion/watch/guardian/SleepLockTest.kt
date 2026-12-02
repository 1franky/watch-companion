package mx.watchcompanion.watch.guardian

import kotlinx.coroutines.test.runTest
import mx.watchcompanion.core.communication.GuardianCommandResult
import mx.watchcompanion.core.communication.GuardianCommandResult.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WC-67: el reloj bloquea el teléfono al dormir, una vez por episodio y nunca con una actividad en curso. */
class SleepLockTest {
    private class MemoryStore : SleepLockStore {
        override var enabled = false
        override var asleepSince: Long? = null
        override var lastChangeAt = 0L
        override var retryPending = false
    }

    private class FakeSignal : SleepSignal {
        var listening = false

        override suspend fun start() {
            listening = true
        }

        override suspend fun stop() {
            listening = false
        }
    }

    private val store = MemoryStore()
    private val signal = FakeSignal()
    private var guardian = true
    private var exercising = false
    private val replies = ArrayDeque<GuardianCommandResult?>()
    private var locks = 0
    private val events = mutableListOf<GuardianEvent>()

    private val sleepLock = SleepLock(
        store = store,
        signal = signal,
        guardianEnabled = { guardian },
        exercising = { exercising },
        lock = {
            locks++
            replies.removeFirstOrNull() ?: GuardianCommandResult("orden-$locks", Outcome.LOCKED)
        },
        record = { events += it },
        clock = { AHORA },
    )

    @Test
    fun alDormirBloqueaSinPreguntar() = runTest {
        sleepLock.setEnabled(true)

        sleepLock.onUserState(UserState.ASLEEP, AHORA - 16 * MIN)

        assertEquals(1, locks)
        assertTrue(signal.listening)
    }

    @Test
    fun unSoloBloqueoPorEpisodio() = runTest {
        sleepLock.setEnabled(true)

        sleepLock.onUserState(UserState.ASLEEP, AHORA - 30 * MIN)
        sleepLock.onUserState(UserState.ASLEEP, AHORA - 20 * MIN)

        assertEquals(1, locks)
    }

    @Test
    fun despuesDeDespertarOtroEpisodioVuelveABloquear() = runTest {
        sleepLock.setEnabled(true)

        sleepLock.onUserState(UserState.ASLEEP, AHORA - 120 * MIN)
        sleepLock.onUserState(UserState.AWAKE, AHORA - 60 * MIN)
        sleepLock.onUserState(UserState.ASLEEP, AHORA - 10 * MIN)

        assertEquals(2, locks)
    }

    @Test
    fun unDormidoAtrasadoTrasElDespertarNoBloquea() = runTest {
        sleepLock.setEnabled(true)

        sleepLock.onUserState(UserState.AWAKE, AHORA - 5 * MIN)
        sleepLock.onUserState(UserState.ASLEEP, AHORA - 20 * MIN)

        assertEquals(0, locks)
    }

    @Test
    fun conActividadEnCursoNoBloqueaYLoAnota() = runTest {
        sleepLock.setEnabled(true)
        exercising = true

        sleepLock.onUserState(UserState.ASLEEP, AHORA - MIN)

        assertEquals(0, locks)
        assertEquals(GuardianEvent(AHORA, GuardianEvent.Kind.SLEEP_LOCK, code = SleepLock.SKIPPED_EXERCISE), events.single())
    }

    @Test
    fun conLaOpcionApagadaNoHaceNada() = runTest {
        sleepLock.onUserState(UserState.ASLEEP, AHORA - MIN)

        assertEquals(0, locks)
        assertFalse(signal.listening)
    }

    @Test
    fun conGuardianDesactivadoNoBloqueaNiEscucha() = runTest {
        sleepLock.setEnabled(true)
        guardian = false
        sleepLock.sync()

        sleepLock.onUserState(UserState.ASLEEP, AHORA - MIN)

        assertEquals(0, locks)
        assertFalse(signal.listening)
    }

    @Test
    fun sinTelefonoReintentaUnaVezAlVolverSiSigueDormido() = runTest {
        sleepLock.setEnabled(true)
        replies += GuardianCommandResult("orden-1", Outcome.UNAVAILABLE, PhoneLock.NO_PHONE)
        replies += GuardianCommandResult("orden-2", Outcome.UNAVAILABLE, PhoneLock.NO_PHONE)

        sleepLock.onUserState(UserState.ASLEEP, AHORA - MIN)
        assertTrue(store.retryPending)
        sleepLock.onPhoneBack()
        sleepLock.onPhoneBack()

        assertEquals(2, locks)
        assertFalse(store.retryPending)
    }

    @Test
    fun sinTelefonoYYaDespiertoNoReintenta() = runTest {
        sleepLock.setEnabled(true)
        replies += GuardianCommandResult("orden-1", Outcome.UNAVAILABLE, PhoneLock.NO_PHONE)

        sleepLock.onUserState(UserState.ASLEEP, AHORA - 30 * MIN)
        sleepLock.onUserState(UserState.AWAKE, AHORA - MIN)
        sleepLock.onPhoneBack()

        assertEquals(1, locks)
    }

    @Test
    fun apagarLaOpcionQuitaElListenerYOlvidaElEpisodio() = runTest {
        sleepLock.setEnabled(true)
        sleepLock.onUserState(UserState.ASLEEP, AHORA - MIN)

        sleepLock.setEnabled(false)

        assertFalse(signal.listening)
        assertEquals(null, store.asleepSince)
        assertFalse(sleepLock.enabled.value)
    }

    private companion object {
        const val MIN = 60_000L
        const val AHORA = 1_764_800_000_000L
    }
}
