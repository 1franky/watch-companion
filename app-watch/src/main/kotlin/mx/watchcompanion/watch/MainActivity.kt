package mx.watchcompanion.watch

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import java.time.LocalDate
import mx.watchcompanion.watch.guardian.DisconnectMonitor
import mx.watchcompanion.watch.guardian.GuardianHistory
import mx.watchcompanion.watch.guardian.GuardianScreen
import mx.watchcompanion.watch.drafts.DraftScreen
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.ambient.AmbientLifecycleObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mx.watchcompanion.core.datalayer.LinkSessionOwner
import mx.watchcompanion.core.permissions.ActivityPermissionChecker
import mx.watchcompanion.core.permissions.CompanionModule
import mx.watchcompanion.core.permissions.DeviceKind
import mx.watchcompanion.core.permissions.ModuleGate
import mx.watchcompanion.core.permissions.ModuleStatus
import mx.watchcompanion.core.permissions.PermissionActions
import mx.watchcompanion.core.permissions.SharedPreferencesModuleSettings
import mx.watchcompanion.watch.live.LiveMetricsState
import mx.watchcompanion.watch.live.SessionMode

class MainActivity : ComponentActivity() {
    private var ambient by mutableStateOf(false)
    private var now by mutableLongStateOf(System.currentTimeMillis())

    /** Modo ambiente (WC-29): la app sigue visible con la pantalla atenuada; el sistema la actualiza cada minuto. */
    private val ambientObserver = AmbientLifecycleObserver(
        this,
        object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                ambient = true
                now = System.currentTimeMillis()
            }

            override fun onUpdateAmbient() {
                now = System.currentTimeMillis()
            }

            override fun onExitAmbient() {
                ambient = false
                now = System.currentTimeMillis()
            }
        },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(ambientObserver)
        val session = (application as LinkSessionOwner).linkSession
        val live = (application as WatchCompanionApp).liveMetrics
        val gate = ModuleGate(
            SharedPreferencesModuleSettings(this),
            ActivityPermissionChecker(this),
            DeviceKind.WATCH,
            Build.VERSION.SDK_INT,
        )
        setContent {
            val link by session.state.collectAsStateWithLifecycle()
            val liveState by live.state.collectAsStateWithLifecycle()
            val zones by (application as WatchCompanionApp).zones.zones.collectAsStateWithLifecycle()
            val activity by (application as WatchCompanionApp).activity.collectAsStateWithLifecycle()
            val finance by (application as WatchCompanionApp).finance.collectAsStateWithLifecycle()
            val financeHidden by (application as WatchCompanionApp).financePrivacy.hidden.collectAsStateWithLifecycle()
            val drafts by (application as WatchCompanionApp).drafts.drafts.collectAsStateWithLifecycle()
            val disconnectDelay by (application as WatchCompanionApp).disconnectMonitor.delayMinutes.collectAsStateWithLifecycle()
            val disconnect by (application as WatchCompanionApp).disconnectMonitor.state.collectAsStateWithLifecycle()
            val phoneLock by (application as WatchCompanionApp).phoneLock.state.collectAsStateWithLifecycle()
            val guardian = (application as WatchCompanionApp).guardian
            val guardianEnabled by guardian.enabled.collectAsStateWithLifecycle()
            val guardianRetention by guardian.retentionDays.collectAsStateWithLifecycle()
            val guardianRevoke by guardian.revoke.collectAsStateWithLifecycle()
            val guardianEvents by (application as WatchCompanionApp).guardianHistory.events.collectAsStateWithLifecycle()
            val sleepLock by (application as WatchCompanionApp).sleepLock.enabled.collectAsStateWithLifecycle()
            // Con una sesión en curso, la app abre directamente en Métricas.
            var screen by rememberSaveable { mutableStateOf(Screen.SUMMARY) }
            val scope = rememberCoroutineScope()
            var velora by remember { mutableStateOf(gate.status(CompanionModule.VELORA)) }
            val requestPermissions = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
            ) { result ->
                gate.onPermissionsRequested(result.keys)
                velora = gate.status(CompanionModule.VELORA)
            }
            // El ícono de la sesión en la esfera (Ongoing Activity, WC-58) viaja en la notificación del servicio, y sin
            // este permiso el sistema la bloquea. Es opcional: si se niega, la sesión arranca igual, sin ícono.
            val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                scope.launch { live.start() }
            }
            val startLive = {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                    scope.launch { live.start() }
                } else {
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            // Modo B (WC-53): la ubicación se pide solo al tocar «Grabar ruta». Si se niega, la sesión lo explica y no
            // arranca; el modo A sigue disponible sin ella.
            val requestRecording = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                scope.launch { live.start(SessionMode.RECORDING) }
            }
            val startRecording = {
                val missing = listOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS,
                )
                    .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) scope.launch { live.start(SessionMode.RECORDING) } else requestRecording.launch(missing.toTypedArray())
            }
            // Aviso de desconexión (WC-45): la notificación es opcional (sin ella solo vibra), se pide al activarlo.
            val requestGuardianNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
            val cycleDisconnectDelay = {
                val next = DisconnectMonitor.next(disconnectDelay)
                (application as WatchCompanionApp).setDisconnectDelay(next)
                if (next != null && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestGuardianNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            // Bloqueo al dormir (WC-67): sin ACTIVITY_RECOGNITION no hay señal de sueño y la opción no se enciende. Las
            // notificaciones son opcionales: sin ellas el resultado queda solo en el historial.
            val requestSleepLock = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
                if (result[Manifest.permission.ACTIVITY_RECOGNITION] == true ||
                    checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
                ) {
                    (application as WatchCompanionApp).setSleepLock(true)
                }
            }
            val toggleSleepLock = {
                if (sleepLock) {
                    (application as WatchCompanionApp).setSleepLock(false)
                } else {
                    val missing = listOf(Manifest.permission.ACTIVITY_RECOGNITION, Manifest.permission.POST_NOTIFICATIONS)
                        .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) (application as WatchCompanionApp).setSleepLock(true) else requestSleepLock.launch(missing.toTypedArray())
                }
            }
            LaunchedEffect(Unit) { session.refresh() }
            val pendingRecordings by (application as WatchCompanionApp).outbox.pending.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) {
                live.attach()
                // attach cierra como parciales las grabaciones que interrumpió un apagado: se ofrecen al teléfono.
                (application as WatchCompanionApp).outbox.offerPending()
                if (live.state.value is LiveMetricsState.Active) screen = Screen.METRICS
            }
            // Fuera de ambiente: cada segundo en Métricas (duración), cada 30 s en Resumen; en ambiente, onUpdateAmbient.
            val tick = if (screen == Screen.METRICS) METRICS_TICK_MS else SUMMARY_TICK_MS
            LaunchedEffect(ambient, tick) {
                while (!ambient) {
                    now = System.currentTimeMillis()
                    delay(tick)
                }
            }
            BackHandler(enabled = screen == Screen.METRICS) { screen = Screen.SUMMARY }
            // Borrador de Nexora (WC-40): su propio «atrás» retrocede paso a paso.
            if (screen == Screen.DRAFT) {
                DraftScreen(
                    options = finance?.options,
                    today = LocalDate.now(),
                    now = System.currentTimeMillis(),
                    onSave = { draft ->
                        scope.launch { (application as WatchCompanionApp).drafts.submit(draft) }
                        screen = Screen.SUMMARY
                    },
                    onCancel = { screen = Screen.SUMMARY },
                )
                return@setContent
            }
            // Historial y revocación de Guardian (WC-47).
            if (screen == Screen.GUARDIAN) {
                GuardianScreen(
                    events = guardianEvents,
                    retentionDays = guardianRetention,
                    onRetention = { (application as WatchCompanionApp).setGuardianRetention(GuardianHistory.nextRetention(guardianRetention)) },
                    revoke = guardianRevoke,
                    onRevoke = { (application as WatchCompanionApp).revokeGuardian() },
                    onBack = { screen = Screen.SUMMARY },
                )
                return@setContent
            }
            // Un permiso revocado desde Ajustes se refleja al volver a la app, sin reiniciarla.
            LifecycleResumeEffect(Unit) {
                velora = gate.status(CompanionModule.VELORA)
                onPauseOrDispose {}
            }
            if (screen == Screen.METRICS) {
                MetricsScreen(state = liveState, now = now, ambient = ambient, zones = zones) { action ->
                    when (action) {
                        LiveAction.START -> startLive()
                        LiveAction.RECORD -> startRecording()
                        LiveAction.PAUSE -> scope.launch { live.pause() }
                        LiveAction.RESUME -> scope.launch { live.resume() }
                        LiveAction.END -> scope.launch { live.end() }
                        LiveAction.DISMISS -> {
                            live.dismiss()
                            screen = Screen.SUMMARY
                        }
                        LiveAction.BACK -> screen = Screen.SUMMARY
                    }
                }
                return@setContent
            }
            SummaryScreen(
                activity = activity,
                finance = finance,
                financeHidden = financeHidden,
                onFinanceHidden = { (application as WatchCompanionApp).financePrivacy.setHidden(it) },
                drafts = drafts,
                onNewDraft = { screen = Screen.DRAFT },
                disconnectDelay = disconnectDelay,
                onDisconnectDelay = cycleDisconnectDelay,
                awaySince = disconnect.since?.takeIf { disconnect.alerted },
                phoneLock = phoneLock,
                onLockPhone = { (application as WatchCompanionApp).lockPhone() },
                guardianEnabled = guardianEnabled,
                onGuardianEnabled = { guardian.setEnabled(it) },
                onGuardianHistory = { screen = Screen.GUARDIAN },
                sleepLock = sleepLock,
                onSleepLock = toggleSleepLock,
                pendingRecordings = pendingRecordings,
                live = liveState,
                onLive = {
                    if (liveState == LiveMetricsState.Idle) startLive()
                    screen = Screen.METRICS
                },
                onRecord = {
                    startRecording()
                    screen = Screen.METRICS
                },
                link = link,
                now = now,
                onCheck = { scope.launch { session.refresh() } },
                ambient = ambient,
                velora = velora,
                onVeloraAction = { action ->
                    when (action) {
                        ModuleAction.ENABLE -> {
                            velora = gate.enable(CompanionModule.VELORA)
                            (velora as? ModuleStatus.NeedsPermissions)
                                ?.takeUnless { it.permanentlyDenied }
                                ?.let { requestPermissions.launch(it.missing.toTypedArray()) }
                        }
                        ModuleAction.REQUEST ->
                            (velora as? ModuleStatus.NeedsPermissions)?.let { requestPermissions.launch(it.missing.toTypedArray()) }
                        ModuleAction.OPEN_SETTINGS -> startActivity(PermissionActions.appSettingsIntent(this))
                        ModuleAction.DISABLE -> {
                            // Sin el permiso la sesión no puede seguir: se termina antes de revocarlo.
                            scope.launch { live.end() }
                            // La ubicación del modo B es opcional y no la lleva el gate: se revoca junto con el módulo.
                            PermissionActions.revokeOnKill(
                                this,
                                gate.disable(CompanionModule.VELORA) + Manifest.permission.ACCESS_FINE_LOCATION +
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                            )
                            velora = gate.status(CompanionModule.VELORA)
                        }
                    }
                },
            )
        }
    }

    private enum class Screen { SUMMARY, METRICS, DRAFT, GUARDIAN }

    private companion object {
        const val SUMMARY_TICK_MS = 30_000L
        const val METRICS_TICK_MS = 1_000L
    }
}
