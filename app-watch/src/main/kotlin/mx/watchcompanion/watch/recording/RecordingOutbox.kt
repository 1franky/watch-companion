package mx.watchcompanion.watch.recording

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bandeja de salida de las grabaciones del modo B (WC-54): ofrece al teléfono cada grabación cerrada y la borra del
 * reloj cuando el teléfono confirma que la tiene. El track crudo no se queda en el reloj más de lo necesario (07 §2).
 *
 * Cada oferta lleva `offeredAt` (WC-66). Si el acuse del teléfono se perdió, volver a publicar el mismo contenido no es un
 * cambio para la Data Layer y la grabación se quedaría en el reloj para siempre; con una marca nueva, el teléfono la
 * vuelve a recibir (es idempotente) y vuelve a dar el acuse. Para no reenviar el GPX en cada llamada, dentro de un mismo
 * proceso se reutiliza la marca durante [REOFFER_AFTER_MS]: en la práctica se reofrece al abrir la app.
 *
 * @param offer publica la grabación en la Data Layer (`RecordingTransfer.offer`).
 */
class RecordingOutbox(
    private val recorder: TrackRecorder,
    private val clock: () -> Long = System::currentTimeMillis,
    private val offer: suspend (id: String, completeness: String, sha256: String, gpx: File, offeredAt: Long) -> Unit,
) {
    private val _pending = MutableStateFlow(0)
    private val offeredAt = mutableMapOf<String, Long>()

    /** Grabaciones cerradas que siguen en el reloj, esperando que el teléfono las confirme. */
    val pending: StateFlow<Int> = _pending.asStateFlow()

    /** Ofrece todas las grabaciones cerradas. Las que no tienen ningún punto no hay qué enviar: se borran. */
    suspend fun offerPending() {
        var count = 0
        for (recording in recorder.list()) {
            if (recording.status == RecordingStatus.RECORDING) continue
            val gpx = recording.gpx
            val sha = recording.gpxSha256
            if (gpx == null || sha == null) {
                recorder.delete(recording.id)
                continue
            }
            count++
            try {
                offer(recording.id, completeness(recording.status), sha, gpx, stamp(recording.id))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Sin Play services o sin espacio: se vuelve a ofrecer la próxima vez.
            }
        }
        _pending.value = count
    }

    /** El teléfono ya la tiene: se borra del reloj. */
    fun accepted(id: String) {
        synchronized(offeredAt) { offeredAt.remove(id) }
        if (recorder.delete(id)) _pending.value = (_pending.value - 1).coerceAtLeast(0)
    }

    /** La marca de la oferta: la misma si se ofreció hace poco en este proceso, una nueva si no. */
    private fun stamp(id: String): Long = synchronized(offeredAt) {
        val now = clock()
        val last = offeredAt[id]
        if (last != null && now - last in 0 until REOFFER_AFTER_MS) {
            last
        } else {
            offeredAt[id] = now
            now
        }
    }

    companion object {
        /** Dentro de un proceso, una oferta más reciente que esto se repite tal cual (sin volver a viajar). */
        const val REOFFER_AFTER_MS: Long = 10 * 60_000

        /** Cómo lo nombra el contrato de Velora (`completeness`). */
        fun completeness(status: RecordingStatus): String =
            if (status == RecordingStatus.PARTIAL) "PARTIAL" else "COMPLETE"
    }
}
