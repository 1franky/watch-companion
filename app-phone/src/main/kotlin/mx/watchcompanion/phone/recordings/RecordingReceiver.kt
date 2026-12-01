package mx.watchcompanion.phone.recordings

import android.os.SystemClock
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import mx.watchcompanion.core.datalayer.RecordingTransfer
import mx.watchcompanion.core.diagnostics.DiagnosticEvent
import mx.watchcompanion.core.diagnostics.DiagnosticModule
import mx.watchcompanion.core.diagnostics.DiagnosticsRecorder
import mx.watchcompanion.core.diagnostics.Outcome

/**
 * Recibe en el teléfono una grabación que ofreció el reloj (WC-54): la guarda en [inbox], verifica su SHA-256 y solo
 * entonces da el acuse, que le permite al reloj borrar su copia.
 *
 * Cada paso deja rastro en el diagnóstico (WC-66): `recording.receive` y `recording.accept`, con el mismo correlation ID.
 * Los dos tienen su propio límite, por debajo del del listener (30 s), para que un tiempo agotado se registre en vez de
 * perderse. Si el acuse falla, la grabación ya quedó guardada y se sube igual; el reloj la reofrecerá y aquí, como
 * [RecordingInbox.receive] es idempotente, se vuelve a dar el acuse.
 */
class RecordingReceiver(
    private val inbox: RecordingInbox,
    private val diagnostics: DiagnosticsRecorder,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val receiveTimeoutMs: Long = RECEIVE_TIMEOUT_MS,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
) {
    /**
     * @param open abre el GPX del data item; quien llama no lo cierra, se cierra aquí.
     * @param accept borra el data item (el acuse).
     * @return `true` si la grabación quedó guardada (hay que subirla), aunque el acuse haya fallado.
     */
    suspend fun receive(
        offered: RecordingTransfer.Offered,
        open: suspend () -> InputStream,
        accept: suspend () -> Unit,
    ): Boolean {
        val correlationId = DiagnosticEvent.newCorrelationId()
        suspend fun log(operation: String, outcome: Outcome, code: String, startedAt: Long) =
            diagnostics.record(DiagnosticModule.LINK, operation, correlationId, outcome, code, elapsed() - startedAt)

        val receiveStart = elapsed()
        val saved = try {
            withTimeoutOrNull(receiveTimeoutMs) {
                open().use { inbox.receive(offered.clientRecordingId, offered.completeness, offered.sha256, it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            log(RECEIVE, Outcome.ERROR, "READ_FAILED", receiveStart)
            return false
        }
        when (saved) {
            null -> {
                log(RECEIVE, Outcome.ERROR, "TIMEOUT", receiveStart)
                return false
            }
            false -> {
                log(RECEIVE, Outcome.ERROR, "SHA256_MISMATCH", receiveStart)
                return false
            }
            true -> log(RECEIVE, Outcome.OK, "SAVED", receiveStart)
        }

        val ackStart = elapsed()
        try {
            val done = withTimeoutOrNull(ackTimeoutMs) { accept() } != null
            if (done) log(ACCEPT, Outcome.OK, "ACKED", ackStart) else log(ACCEPT, Outcome.ERROR, "TIMEOUT", ackStart)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            log(ACCEPT, Outcome.ERROR, "ACK_FAILED", ackStart)
        }
        return true
    }

    companion object {
        const val RECEIVE = "recording.receive"
        const val ACCEPT = "recording.accept"

        /** Guardar el GPX; el listener corta a los 30 s. */
        const val RECEIVE_TIMEOUT_MS = 20_000L

        /** Borrar el data item como acuse. */
        const val ACK_TIMEOUT_MS = 5_000L
    }
}
