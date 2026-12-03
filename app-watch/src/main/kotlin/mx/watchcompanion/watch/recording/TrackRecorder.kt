package mx.watchcompanion.watch.recording

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.UUID
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Un punto del track del reloj. Lo que falta es `null`, nunca 0 (02 §5). */
data class TrackPoint(
    val timeEpochMs: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val heartRateBpm: Int? = null,
)

/** Lectura de frecuencia cardíaca con su hora, para asociarla al punto GPS más cercano. */
data class HeartRateSample(val timeEpochMs: Long, val bpm: Int)

/** Altitud barométrica (Health Services `ABSOLUTE_ELEVATION`) con su hora, para asociarla al punto GPS más cercano. */
data class ElevationSample(val timeEpochMs: Long, val meters: Double)

/** Avance de la grabación en curso. */
data class RecordingProgress(val points: Int, val distanceMeters: Double)

/** Estado de una grabación guardada en el reloj. */
enum class RecordingStatus {
    /** En curso, o interrumpida sin cerrar (se descubre al abrir la app: ver [TrackRecorder.recover]). */
    RECORDING,

    /** Terminada por el usuario o por Health Services con normalidad. */
    FINISHED,

    /** Interrumpida (batería agotada, proceso muerto) y cerrada después con los puntos que alcanzaron a guardarse. */
    PARTIAL,
}

data class RecordingSummary(
    val id: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long?,
    val status: RecordingStatus,
    val points: Int,
    val distanceMeters: Double,
    /** GPX listo para Velora; `null` mientras se graba o si no hubo ningún punto. */
    val gpx: File?,
    /** SHA-256 del GPX (02 §6): detecta reenvíos idénticos, no es la clave semántica. */
    val gpxSha256: String?,
)

/**
 * Grabación GPS del modo B (WC-53): guarda el track del reloj en su almacenamiento privado, punto por punto, para que
 * sobreviva a un cierre de la app o a quedarse sin batería.
 *
 * Cada grabación es una carpeta `<raíz>/<uuid>/` con:
 * - `meta.properties`: id, inicio, fin y estado. Se reescribe de forma atómica (archivo temporal y `rename`).
 * - `points.csv`: diario de solo-añadir, una línea por punto, sincronizado a disco en cada lote. Si el reloj se apaga a
 *   media escritura, la última línea queda cortada y se descarta al leer: se pierde como mucho el último lote.
 * - `hr.csv`: diario aparte de las lecturas de FC (WC-63), con las mismas garantías. La FC y el GPS llegan en lotes
 *   distintos y desfasados (sobre todo con la pantalla apagada), así que no se unen al llegar: se unen al cerrar.
 * - `elevation.csv`: diario aparte de la altitud barométrica (WC-65), igual que la FC: se une a los puntos al cerrar. Si
 *   hay lectura barométrica cerca de un punto, gana a la altitud del GPS (que este reloj no da).
 * - `track.gpx`: se genera al cerrar la grabación. Es lo que se subirá a Velora como fuente secundaria (WC-54); nunca a
 *   Strava (02 §7). El reloj no tiene red propia: no puede subir nada por su cuenta.
 *
 * El UUID se genera al empezar y no cambia aunque la app se reinicie: es la identidad estable de la fuente Watch (02 §6).
 */
class TrackRecorder(
    private val root: File,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private var current: Open? = null

    private class Open(val id: String, val dir: File, val startedAt: Long) {
        var points = 0
        var distance = 0.0
        var last: TrackPoint? = null
        var lastHeartRateAt: Long? = null
        var lastElevationAt: Long? = null
    }

    /** Id de la grabación abierta en este proceso, si hay una. */
    @get:Synchronized
    val activeId: String? get() = current?.id

    /** Empieza una grabación nueva y devuelve su id. Si ya había una abierta, la cierra antes como parcial. */
    @Synchronized
    fun begin(startedAtEpochMs: Long): String {
        current?.let { close(it, RecordingStatus.PARTIAL, it.last?.timeEpochMs ?: it.startedAt) }
        val id = newId()
        val dir = File(root, id).apply { mkdirs() }
        writeMeta(dir, Meta(id, startedAtEpochMs, null, RecordingStatus.RECORDING))
        current = Open(id, dir, startedAtEpochMs)
        return id
    }

    /**
     * Retoma en este proceso la grabación que quedó en [RecordingStatus.RECORDING] (la app se reinició con el ejercicio
     * aún en curso en Health Services). Devuelve su id, o `null` si no había ninguna.
     */
    @Synchronized
    fun resume(): String? {
        current?.let { return it.id }
        val (dir, meta) = recordings().firstOrNull { it.second.status == RecordingStatus.RECORDING } ?: return null
        val open = Open(meta.id, dir, meta.startedAt)
        readPoints(dir).forEach { open.track(it) }
        open.lastHeartRateAt = readHeartRates(dir).lastOrNull()?.timeEpochMs
        open.lastElevationAt = readElevations(dir).lastOrNull()?.timeEpochMs
        current = open
        return open.id
    }

    /**
     * Agrega un lote: [locations] tal como llegan de Health Services y las lecturas de FC y de altitud barométrica del
     * mismo lote. Cada uno va a su diario; la FC y la altitud se asocian a los puntos al cerrar (lectura más cercana a
     * ±[HR_MATCH_WINDOW_MS] y ±[ELEVATION_MATCH_WINDOW_MS]), porque una lectura puede llegar en un lote anterior o
     * posterior al de sus puntos.
     *
     * Se descartan coordenadas inválidas, lecturas no positivas o imposibles y lo que no avanza en el tiempo (un lote
     * repetido no duplica nada).
     */
    @Synchronized
    fun append(
        locations: List<TrackPoint>,
        heartRates: List<HeartRateSample>,
        elevations: List<ElevationSample> = emptyList(),
    ) {
        val open = current ?: return
        val acceptedElevations = mutableListOf<ElevationSample>()
        for (sample in elevations.sortedBy { it.timeEpochMs }) {
            if (!sample.meters.isPlausibleAltitude()) continue
            val lastTime = acceptedElevations.lastOrNull()?.timeEpochMs ?: open.lastElevationAt
            if (lastTime != null && sample.timeEpochMs <= lastTime) continue
            acceptedElevations += sample
        }
        if (acceptedElevations.isNotEmpty()) {
            appendLines(
                File(open.dir, ELEVATIONS),
                acceptedElevations.joinToString(separator = "") { "${it.timeEpochMs},${"%.1f".format(Locale.ROOT, it.meters)}\n" },
            )
            open.lastElevationAt = acceptedElevations.last().timeEpochMs
        }

        val acceptedHr = mutableListOf<HeartRateSample>()
        for (sample in heartRates.sortedBy { it.timeEpochMs }) {
            if (sample.bpm <= 0) continue
            val lastTime = acceptedHr.lastOrNull()?.timeEpochMs ?: open.lastHeartRateAt
            if (lastTime != null && sample.timeEpochMs <= lastTime) continue
            acceptedHr += sample
        }
        if (acceptedHr.isNotEmpty()) {
            appendLines(File(open.dir, HEART_RATES), acceptedHr.joinToString(separator = "") { "${it.timeEpochMs},${it.bpm}\n" })
            open.lastHeartRateAt = acceptedHr.last().timeEpochMs
        }

        val accepted = mutableListOf<TrackPoint>()
        for (raw in locations.sortedBy { it.timeEpochMs }) {
            if (!raw.isValid()) continue
            val lastTime = (accepted.lastOrNull() ?: open.last)?.timeEpochMs
            if (lastTime != null && raw.timeEpochMs <= lastTime) continue
            accepted += raw.copy(altitudeMeters = raw.altitudeMeters?.takeIf { it.isPlausibleAltitude() })
        }
        if (accepted.isEmpty()) return
        appendLines(File(open.dir, POINTS), accepted.joinToString(separator = "") { it.toCsvLine() })
        accepted.forEach { open.track(it) }
    }

    /** Puntos y distancia de la grabación abierta, para la pantalla. */
    @Synchronized
    fun progress(): RecordingProgress? = current?.let { RecordingProgress(it.points, it.distance) }

    /** Descarta la grabación abierta sin dejar rastro (el ejercicio no llegó a empezar). */
    @Synchronized
    fun discard() {
        val open = current ?: return
        open.dir.deleteRecursively()
        current = null
    }

    /** Cierra la grabación abierta: genera el GPX y la marca como terminada. */
    @Synchronized
    fun finish(endedAtEpochMs: Long): RecordingSummary? {
        val open = current ?: return null
        return close(open, RecordingStatus.FINISHED, endedAtEpochMs)
    }

    /**
     * Cierra como [RecordingStatus.PARTIAL] las grabaciones que quedaron abiertas sin un ejercicio en curso (el reloj se
     * apagó o el proceso murió). Se llama al abrir la app cuando Health Services ya no tiene el ejercicio.
     */
    @Synchronized
    fun recover(): List<RecordingSummary> = recordings()
        .filter { (_, meta) -> meta.status == RecordingStatus.RECORDING && meta.id != current?.id }
        .map { (dir, meta) ->
            val open = Open(meta.id, dir, meta.startedAt)
            readPoints(dir).forEach { open.track(it) }
            close(open, RecordingStatus.PARTIAL, open.last?.timeEpochMs ?: meta.startedAt)
        }

    /** Grabaciones guardadas, de la más reciente a la más antigua. */
    @Synchronized
    fun list(): List<RecordingSummary> = recordings().map { (dir, meta) ->
        val open = Open(meta.id, dir, meta.startedAt)
        readPoints(dir).forEach { open.track(it) }
        summary(open, meta)
    }

    /**
     * Borra una grabación cerrada (el teléfono confirmó que la tiene, WC-54). Nunca la abierta: devuelve `false`.
     */
    @Synchronized
    fun delete(id: String): Boolean {
        if (current?.id == id) return false
        val dir = File(root, id)
        val meta = readMeta(dir) ?: return false
        if (meta.status == RecordingStatus.RECORDING) return false
        return dir.deleteRecursively()
    }

    private fun close(open: Open, status: RecordingStatus, endedAt: Long): RecordingSummary {
        val points = withElevations(withHeartRates(readPoints(open.dir), readHeartRates(open.dir)), readElevations(open.dir))
        val gpx = File(open.dir, GPX)
        if (points.isNotEmpty()) {
            val tmp = File(open.dir, "$GPX.tmp")
            tmp.writeText(GpxWriter.write(open.startedAt, points))
            tmp.renameTo(gpx)
        }
        val meta = Meta(open.id, open.startedAt, endedAt, status)
        writeMeta(open.dir, meta)
        if (current === open) current = null
        return summary(open, meta)
    }

    private fun summary(open: Open, meta: Meta): RecordingSummary {
        val gpx = File(open.dir, GPX).takeIf { it.isFile && meta.status != RecordingStatus.RECORDING }
        return RecordingSummary(
            id = meta.id,
            startedAtEpochMs = meta.startedAt,
            endedAtEpochMs = meta.endedAt,
            status = meta.status,
            points = open.points,
            distanceMeters = open.distance,
            gpx = gpx,
            gpxSha256 = gpx?.let { sha256(it) },
        )
    }

    private fun Open.track(point: TrackPoint) {
        last?.let { distance += haversineMeters(it, point) }
        last = point
        points++
    }

    private fun recordings(): List<Pair<File, Meta>> = root.listFiles().orEmpty()
        .filter { it.isDirectory }
        .mapNotNull { dir -> readMeta(dir)?.let { dir to it } }
        .sortedByDescending { it.second.startedAt }

    private data class Meta(val id: String, val startedAt: Long, val endedAt: Long?, val status: RecordingStatus)

    private fun writeMeta(dir: File, meta: Meta) {
        val props = Properties().apply {
            setProperty("id", meta.id)
            setProperty("startedAt", meta.startedAt.toString())
            meta.endedAt?.let { setProperty("endedAt", it.toString()) }
            setProperty("status", meta.status.name)
        }
        val tmp = File(dir, "$META.tmp")
        FileOutputStream(tmp).use { out ->
            props.store(out, null)
            out.fd.sync()
        }
        tmp.renameTo(File(dir, META))
    }

    private fun readMeta(dir: File): Meta? {
        val file = File(dir, META).takeIf { it.isFile } ?: return null
        val props = Properties().apply { file.inputStream().use { load(it) } }
        return Meta(
            id = props.getProperty("id") ?: return null,
            startedAt = props.getProperty("startedAt")?.toLongOrNull() ?: return null,
            endedAt = props.getProperty("endedAt")?.toLongOrNull(),
            status = props.getProperty("status")?.let { runCatching { RecordingStatus.valueOf(it) }.getOrNull() } ?: return null,
        )
    }

    /** Añade al diario y lo sincroniza a disco antes de volver. */
    private fun appendLines(file: File, lines: String) {
        FileOutputStream(file, true).use { out ->
            out.write(lines.toByteArray())
            out.fd.sync()
        }
    }

    /** Lee el diario de puntos; una línea incompleta o ilegible (escritura cortada) se ignora. */
    private fun readPoints(dir: File): List<TrackPoint> = completeLines(File(dir, POINTS)).mapNotNull { parseCsvLine(it) }.toList()

    /** Lee el diario de FC (no existe en grabaciones anteriores a WC-63: entonces no hay lecturas). */
    private fun readHeartRates(dir: File): List<HeartRateSample> = completeLines(File(dir, HEART_RATES)).mapNotNull { line ->
        val f = line.split(',')
        if (f.size != 2) return@mapNotNull null
        val time = f[0].toLongOrNull() ?: return@mapNotNull null
        val bpm = f[1].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        HeartRateSample(time, bpm)
    }.toList()

    /** Lee el diario de altitud barométrica (no existe en grabaciones anteriores a WC-65). */
    private fun readElevations(dir: File): List<ElevationSample> = completeLines(File(dir, ELEVATIONS)).mapNotNull { line ->
        val f = line.split(',')
        if (f.size != 2) return@mapNotNull null
        val time = f[0].toLongOrNull() ?: return@mapNotNull null
        val meters = f[1].toDoubleOrNull()?.takeIf { it.isPlausibleAltitude() } ?: return@mapNotNull null
        ElevationSample(time, meters)
    }.toList()

    /** Solo cuentan las líneas terminadas en salto de línea: la última sin él quedó a medio escribir. */
    private fun completeLines(file: File): Sequence<String> {
        if (!file.isFile) return emptySequence()
        val text = file.readText()
        return text.substring(0, text.lastIndexOf('\n') + 1).lineSequence()
    }

    companion object {
        /** Ventana para asociar una lectura de FC a un punto GPS. */
        const val HR_MATCH_WINDOW_MS = 5_000L

        /** Ventana para asociar una altitud barométrica a un punto GPS: la altitud cambia despacio, se tolera más. */
        const val ELEVATION_MATCH_WINDOW_MS = 10_000L

        private const val META = "meta.properties"
        private const val POINTS = "points.csv"
        private const val HEART_RATES = "hr.csv"
        private const val ELEVATIONS = "elevation.csv"
        private const val GPX = "track.gpx"
        private const val EARTH_RADIUS_M = 6_371_008.8

        /** Altitud que se puede creer: Health Services marca la ausente con `Double.MAX_VALUE` (WC-63). */
        private const val MIN_ALTITUDE_M = -500.0
        private const val MAX_ALTITUDE_M = 9_000.0

        internal fun Double.isPlausibleAltitude(): Boolean = isFinite() && this in MIN_ALTITUDE_M..MAX_ALTITUDE_M

        /** FC más cercana a [timeEpochMs] dentro de ±[HR_MATCH_WINDOW_MS]. [samples] debe venir ordenada por tiempo. */
        internal fun nearestHeartRate(samples: List<HeartRateSample>, timeEpochMs: Long): Int? {
            if (samples.isEmpty()) return null
            val i = samples.binarySearchBy(timeEpochMs) { it.timeEpochMs }.let { if (it >= 0) it else -it - 1 }
            return listOfNotNull(samples.getOrNull(i - 1), samples.getOrNull(i))
                .filter { abs(it.timeEpochMs - timeEpochMs) <= HR_MATCH_WINDOW_MS && it.bpm > 0 }
                .minByOrNull { abs(it.timeEpochMs - timeEpochMs) }?.bpm
        }

        /** Une la FC con los puntos al cerrar. Un punto que ya traía FC la conserva. */
        internal fun withHeartRates(points: List<TrackPoint>, heartRates: List<HeartRateSample>): List<TrackPoint> {
            if (heartRates.isEmpty()) return points
            val sorted = heartRates.sortedBy { it.timeEpochMs }
            return points.map { p -> if (p.heartRateBpm != null) p else p.copy(heartRateBpm = nearestHeartRate(sorted, p.timeEpochMs)) }
        }

        /** Altitud más cercana a [timeEpochMs] dentro de ±[ELEVATION_MATCH_WINDOW_MS]. [samples] ordenada por tiempo. */
        internal fun nearestElevation(samples: List<ElevationSample>, timeEpochMs: Long): Double? {
            if (samples.isEmpty()) return null
            val i = samples.binarySearchBy(timeEpochMs) { it.timeEpochMs }.let { if (it >= 0) it else -it - 1 }
            return listOfNotNull(samples.getOrNull(i - 1), samples.getOrNull(i))
                .filter { abs(it.timeEpochMs - timeEpochMs) <= ELEVATION_MATCH_WINDOW_MS }
                .minByOrNull { abs(it.timeEpochMs - timeEpochMs) }?.meters
        }

        /** Une la altitud barométrica con los puntos al cerrar. Si hay lectura cercana, gana a la del GPS. */
        internal fun withElevations(points: List<TrackPoint>, elevations: List<ElevationSample>): List<TrackPoint> {
            if (elevations.isEmpty()) return points
            val sorted = elevations.sortedBy { it.timeEpochMs }
            return points.map { p -> nearestElevation(sorted, p.timeEpochMs)?.let { p.copy(altitudeMeters = it) } ?: p }
        }

        internal fun haversineMeters(a: TrackPoint, b: TrackPoint): Double {
            val dLat = Math.toRadians(b.latitude - a.latitude)
            val dLon = Math.toRadians(b.longitude - a.longitude)
            val h = sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) * sin(dLon / 2).let { it * it }
            return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }

        private fun TrackPoint.isValid() = !latitude.isNaN() && !longitude.isNaN() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0 && !(latitude == 0.0 && longitude == 0.0)

        private fun TrackPoint.toCsvLine(): String = listOf(
            timeEpochMs.toString(),
            "%.7f".format(Locale.ROOT, latitude),
            "%.7f".format(Locale.ROOT, longitude),
            altitudeMeters?.takeUnless { it.isNaN() }?.let { "%.1f".format(Locale.ROOT, it) }.orEmpty(),
            heartRateBpm?.toString().orEmpty(),
        ).joinToString(",") + "\n"

        private fun parseCsvLine(line: String): TrackPoint? {
            val f = line.split(',')
            if (f.size != 5) return null
            return TrackPoint(
                timeEpochMs = f[0].toLongOrNull() ?: return null,
                latitude = f[1].toDoubleOrNull() ?: return null,
                longitude = f[2].toDoubleOrNull() ?: return null,
                altitudeMeters = f[3].takeIf { it.isNotEmpty() }?.let { it.toDoubleOrNull() ?: return null },
                heartRateBpm = f[4].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: return null },
            )
        }

        private fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }
}
