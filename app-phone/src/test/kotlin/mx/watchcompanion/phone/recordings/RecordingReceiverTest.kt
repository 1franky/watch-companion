package mx.watchcompanion.phone.recordings

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import mx.watchcompanion.core.datalayer.RecordingTransfer
import mx.watchcompanion.core.diagnostics.DiagnosticModule
import mx.watchcompanion.core.diagnostics.DiagnosticsRecorder
import mx.watchcompanion.core.diagnostics.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** WC-66: recibir y dar el acuse de una grabación del reloj deja rastro, también cuando se agota el tiempo. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class RecordingReceiverTest {
    private data class Logged(val operation: String, val outcome: Outcome, val code: String, val correlationId: String)

    private val root: File = Files.createTempDirectory("inbox").toFile()
    private val inbox = RecordingInbox(root)
    private val logged = mutableListOf<Logged>()
    private val diagnostics = object : DiagnosticsRecorder {
        override suspend fun record(
            module: DiagnosticModule,
            operation: String,
            correlationId: String,
            outcome: Outcome,
            code: String,
            durationMs: Long,
        ) {
            assertEquals(DiagnosticModule.LINK, module)
            logged += Logged(operation, outcome, code, correlationId)
        }
    }
    private val receiver = RecordingReceiver(inbox, diagnostics, elapsed = { 0L }, receiveTimeoutMs = 1_000, ackTimeoutMs = 1_000)

    private val gpx = "<gpx/>".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(gpx).joinToString("") { "%02x".format(it) }
    private val id = "5b8265c2-b81a-4f46-b27e-47ad13377a42"
    private fun offered(sha256: String = sha) =
        RecordingTransfer.Offered(Uri.parse("wear://nodo/wc/recording/$id"), id, "COMPLETE", sha256)

    @Test
    fun guardaDaElAcuseYRegistraAmbosConElMismoCorrelationId() = runTest {
        var acked = false

        val saved = receiver.receive(offered(), open = { ByteArrayInputStream(gpx) }, accept = { acked = true })

        assertTrue(saved)
        assertTrue(acked)
        assertEquals(listOf("recording.receive" to "SAVED", "recording.accept" to "ACKED"), logged.map { it.operation to it.code })
        assertEquals(1, logged.map { it.correlationId }.distinct().size)
    }

    @Test
    fun unShaDistintoNoDaElAcuse() = runTest {
        var acked = false

        val saved = receiver.receive(offered(sha256 = "0".repeat(64)), open = { ByteArrayInputStream(gpx) }, accept = { acked = true })

        assertFalse(saved)
        assertFalse(acked)
        assertEquals(Logged("recording.receive", Outcome.ERROR, "SHA256_MISMATCH", logged.single().correlationId), logged.single())
    }

    @Test
    fun siNoSePuedeLeerElAssetSeRegistraYNoHayAcuse() = runTest {
        val saved = receiver.receive(offered(), open = { error("asset no disponible") }, accept = { error("no debe llamarse") })

        assertFalse(saved)
        assertEquals("READ_FAILED", logged.single().code)
    }

    @Test
    fun unAcuseQueTardaDemasiadoQuedaRegistradoYLaGrabacionSeSubeIgual() = runTest {
        val saved = receiver.receive(offered(), open = { ByteArrayInputStream(gpx) }, accept = { awaitCancellation() })

        assertTrue(saved)
        assertEquals(Logged("recording.accept", Outcome.ERROR, "TIMEOUT", logged.last().correlationId), logged.last())
        assertEquals(1, inbox.entries().size)
    }

    @Test
    fun unAcuseQueFallaQuedaRegistrado() = runTest {
        val saved = receiver.receive(offered(), open = { ByteArrayInputStream(gpx) }, accept = { error("Play services") })

        assertTrue(saved)
        assertEquals("ACK_FAILED", logged.last().code)
    }

    @Test
    fun unaReofertaDeLoQueYaTieneVuelveADarElAcuse() = runTest {
        var acks = 0
        receiver.receive(offered(), open = { ByteArrayInputStream(gpx) }, accept = { acks++ })

        receiver.receive(offered(), open = { ByteArrayInputStream(gpx) }, accept = { acks++ })

        assertEquals(2, acks)
        assertEquals(1, inbox.entries().size)
    }
}
