package mx.watchcompanion.watch.recording

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WC-54: el reloj ofrece sus grabaciones cerradas y las borra solo cuando el teléfono las confirma. */
class RecordingOutboxTest {
    private val root: File = Files.createTempDirectory("recordings").toFile()
    private val recorder = TrackRecorder(root)
    private val offered = mutableListOf<Triple<String, String, String>>()
    private val stamps = mutableListOf<Long>()
    private var now = 1_764_100_000_000L
    private val outbox = RecordingOutbox(recorder, clock = { now }) { id, completeness, sha, gpx, offeredAt ->
        assertTrue(gpx.isFile)
        offered += Triple(id, completeness, sha)
        stamps += offeredAt
    }
    private val t0 = 1_764_000_000_000L

    private fun finished(): RecordingSummary {
        recorder.begin(t0)
        recorder.append(listOf(TrackPoint(t0 + 1_000, 19.4, -99.1), TrackPoint(t0 + 2_000, 19.401, -99.1)), emptyList())
        return recorder.finish(t0 + 3_000)!!
    }

    @Test
    fun ofreceLasCerradasConSuShaYNoLaQueSigueGrabando() = runTest {
        val done = finished()
        recorder.begin(t0 + 10_000) // en curso

        outbox.offerPending()

        assertEquals(listOf(Triple(done.id, "COMPLETE", done.gpxSha256!!)), offered)
        assertEquals(1, outbox.pending.value)
    }

    @Test
    fun lasParcialesViajanComoParciales() = runTest {
        recorder.begin(t0)
        recorder.append(listOf(TrackPoint(t0 + 1_000, 19.4, -99.1)), emptyList())
        TrackRecorder(root).recover()

        outbox.offerPending()

        assertEquals("PARTIAL", offered.single().second)
    }

    @Test
    fun alConfirmarlaElTelefonoSeBorraDelReloj() = runTest {
        val done = finished()
        outbox.offerPending()

        outbox.accepted(done.id)

        assertEquals(0, outbox.pending.value)
        assertTrue(recorder.list().isEmpty())
    }

    @Test
    fun unAcuseNoBorraLaGrabacionEnCurso() = runTest {
        val id = recorder.begin(t0)
        outbox.accepted(id)
        assertEquals(id, recorder.activeId)
        assertTrue(File(root, id).isDirectory)
    }

    @Test
    fun unaGrabacionSinPuntosNoSeOfreceYSeBorra() = runTest {
        recorder.begin(t0)
        recorder.finish(t0 + 60_000)

        outbox.offerPending()

        assertTrue(offered.isEmpty())
        assertTrue(recorder.list().isEmpty())
    }

    @Test
    fun unFalloAlOfrecerNoPierdeLaGrabacion() = runTest {
        finished()
        val failing = RecordingOutbox(recorder) { _, _, _, _, _ -> error("sin Play services") }

        failing.offerPending()

        assertEquals(1, failing.pending.value)
        assertEquals(1, recorder.list().size)
    }

    @Test
    fun unProcesoNuevoLaReofreceConOtraMarcaAunqueElGpxSeaElMismo() = runTest {
        finished()
        outbox.offerPending()
        // La app se cerró sin recibir el acuse; al abrirla de nuevo hay otra bandeja y otra hora.
        now += 60_000
        val otraVez = RecordingOutbox(recorder, clock = { now }) { _, _, _, _, offeredAt -> stamps += offeredAt }

        otraVez.offerPending()

        assertEquals(2, stamps.size)
        assertNotEquals(stamps[0], stamps[1])
    }

    @Test
    fun enElMismoProcesoUnaOfertaRecienteSeRepiteConLaMismaMarca() = runTest {
        finished()
        outbox.offerPending()
        now += RecordingOutbox.REOFFER_AFTER_MS - 1

        outbox.offerPending()

        assertEquals(listOf(stamps[0], stamps[0]), stamps)
    }

    @Test
    fun enElMismoProcesoPasadoElPlazoSeReofreceConMarcaNueva() = runTest {
        finished()
        outbox.offerPending()
        now += RecordingOutbox.REOFFER_AFTER_MS

        outbox.offerPending()

        assertEquals(now, stamps[1])
        assertNotEquals(stamps[0], stamps[1])
    }

    @Test
    fun unAcuseRepetidoNoRompeNada() = runTest {
        val done = finished()
        outbox.offerPending()

        outbox.accepted(done.id)
        outbox.accepted(done.id)

        assertEquals(0, outbox.pending.value)
        assertTrue(recorder.list().isEmpty())
    }
}
