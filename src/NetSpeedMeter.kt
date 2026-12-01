package com.netspeedmeter

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import android.net.TrafficStats
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Sessiýa dowamynda Wi-Fi we mobil maglumat aýry hasaplanýar (baýt). */
data class Totals(
    val wifiDown: Long = 0,
    val wifiUp: Long = 0,
    val mobDown: Long = 0,
    val mobUp: Long = 0,
)

/** Ölçeg birligi sazlamalary (SharedPreferences-de saklanýar). */
object UnitSettings {
    /** bits=false → Baýt (KB/s); bits=true → Bit (Kbps). auto=true → B/KB/MB awtomatiki. */
    data class Value(val bits: Boolean = false, val auto: Boolean = false)

    private const val PREFS = "prefs"
    private const val KEY_BITS = "unit_bits"
    private const val KEY_AUTO = "unit_auto"

    private val _state = MutableStateFlow(Value())
    val state: StateFlow<Value> = _state.asStateFlow()
    private var loaded = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context) {
        if (loaded) return
        val p = prefs(context)
        _state.value = Value(
            bits = p.getBoolean(KEY_BITS, false),
            auto = p.getBoolean(KEY_AUTO, false),
        )
        loaded = true
    }

    fun setBits(context: Context, bits: Boolean) {
        _state.update { it.copy(bits = bits) }
        prefs(context).edit().putBoolean(KEY_BITS, bits).apply()
    }

    fun setAuto(context: Context, auto: Boolean) {
        _state.update { it.copy(auto = auto) }
        prefs(context).edit().putBoolean(KEY_AUTO, auto).apply()
    }
}

object SpeedRepository {
    const val MAX_POINTS = 60

    data class State(
        val running: Boolean = false,
        val down: Long = 0,
        val up: Long = 0,
        val totals: Totals = Totals(),
        val downHistory: List<Long> = emptyList(),
        val upHistory: List<Long> = emptyList(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun reset(running: Boolean) {
        _state.value = State(running = running)
    }

    fun update(down: Long, up: Long, totals: Totals) {
        _state.update {
            it.copy(
                down = down,
                up = up,
                totals = totals,
                downHistory = (it.downHistory + down).takeLast(MAX_POINTS),
                upHistory = (it.upHistory + up).takeLast(MAX_POINTS),
            )
        }
    }
}

/** Tizligi saýlanan birlikde görkezýär. Esasy: KB/s. */
fun formatSpeed(bytesPerSec: Long, cfg: UnitSettings.Value): Pair<String, String> {
    val bits = cfg.bits
    val v = if (bits) bytesPerSec * 8.0 else bytesPerSec.toDouble()
    val base = if (bits) 1000.0 else 1024.0
    val (value, unit) = when {
        cfg.auto && v < base -> v to (if (bits) "bps" else "B/s")
        cfg.auto && v >= base * base -> v / (base * base) to (if (bits) "Mbps" else "MB/s")
        else -> v / base to (if (bits) "Kbps" else "KB/s")
    }
    val text = when {
        unit == "B/s" || unit == "bps" -> String.format(Locale.US, "%.0f", value)
        value < 1000.0 -> String.format(Locale.US, "%.1f", value)
        else -> String.format(Locale.US, "%.0f", value)
    }
    return text to unit
}

/** Jemi mukdary hemişe MB-de. */
fun formatMB(bytes: Long): String =
    String.format(Locale.US, "%.2f MB", bytes / 1048576.0)

fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
}

/** Status bar belgisi üçin gysga san + birlik (mysal: "1.2" / "M"). */
fun iconParts(bytesPerSec: Long, cfg: UnitSettings.Value): Pair<String, String> {
    val bits = cfg.bits
    val v = if (bits) bytesPerSec * 8.0 else bytesPerSec.toDouble()
    val base = if (bits) 1000.0 else 1024.0
    val k = v / base
    val (value, unit) = when {
        cfg.auto && v < base -> v to (if (bits) "b" else "B")
        k < 1000.0 -> k to (if (bits) "Kb" else "K")
        else -> k / base to (if (bits) "Mb" else "M")
    }
    val text = if (value < 10.0) String.format(Locale.US, "%.1f", value)
    else String.format(Locale.US, "%.0f", value)
    return text to unit
}

class SpeedService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        setEnabled(this, true)
        UnitSettings.load(this)
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(0, 0, Totals(), UnitSettings.state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        if (job == null) {
            SpeedRepository.reset(true)
            job = scope.launch { measureLoop() }
        }
        return START_STICKY
    }

    private fun mobileRx(): Long = TrafficStats.getMobileRxBytes().coerceAtLeast(0L)
    private fun mobileTx(): Long = TrafficStats.getMobileTxBytes().coerceAtLeast(0L)

    private suspend fun measureLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        var lastRx = TrafficStats.getTotalRxBytes()
        var lastTx = TrafficStats.getTotalTxBytes()
        var lastMRx = mobileRx()
        var lastMTx = mobileTx()
        var lastTime = SystemClock.elapsedRealtime()
        var totals = Totals()

        while (currentCoroutineContext().isActive) {
            delay(1000)
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            val mRx = mobileRx()
            val mTx = mobileTx()
            val now = SystemClock.elapsedRealtime()
            val seconds = ((now - lastTime) / 1000.0).coerceAtLeast(0.001)

            val dRx = (rx - lastRx).coerceAtLeast(0)
            val dTx = (tx - lastTx).coerceAtLeast(0)
            val dMRx = (mRx - lastMRx).coerceAtLeast(0).coerceAtMost(dRx)
            val dMTx = (mTx - lastMTx).coerceAtLeast(0).coerceAtMost(dTx)

            // Mobil = mobil interfeýs; Wi-Fi = galan ähli (jemi - mobil)
            totals = Totals(
                wifiDown = totals.wifiDown + (dRx - dMRx),
                wifiUp = totals.wifiUp + (dTx - dMTx),
                mobDown = totals.mobDown + dMRx,
                mobUp = totals.mobUp + dMTx,
            )

            val down = (dRx / seconds).toLong()
            val up = (dTx / seconds).toLong()

            lastRx = rx
            lastTx = tx
            lastMRx = mRx
            lastMTx = mTx
            lastTime = now

            SpeedRepository.update(down, up, totals)
            nm.notify(NOTIF_ID, buildNotification(down, up, totals, UnitSettings.state.value))
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Tizlik",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            description = "Internet tizligini görkezýär"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(
        down: Long,
        up: Long,
        totals: Totals,
        cfg: UnitSettings.Value,
    ): Notification {
        val (dv, du) = formatSpeed(down, cfg)
        val (uv, uu) = formatSpeed(up, cfg)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SpeedService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Bildiriş süýşürilip aýrylsa, ýene dessine görkezmek üçin
        val reviveIntent = PendingIntent.getService(
            this, 2,
            Intent(this, SpeedService::class.java).setAction(ACTION_REVIVE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val wifiLine = "Wi-Fi: ↓ ${formatMB(totals.wifiDown)}   ↑ ${formatMB(totals.wifiUp)}"
        val mobLine = "Mobil: ↓ ${formatMB(totals.mobDown)}   ↑ ${formatMB(totals.mobUp)}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setDeleteIntent(reviveIntent)
            .setSmallIcon(IconCompat.createWithBitmap(speedIcon(down, cfg)))
            .setContentTitle("↓ $dv $du    ↑ $uv $uu")
            .setContentText(wifiLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$wifiLine\n$mobLine"))
            .setContentIntent(openIntent)
            .addAction(0, "Duruz", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** Status bar-da tizligi görkezýän dinamiki belgi. */
    private fun speedIcon(bytesPerSec: Long, cfg: UnitSettings.Value): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val (number, unit) = iconParts(bytesPerSec, cfg)

        paint.textSize = 64f
        val w = paint.measureText(number)
        if (w > size * 0.96f) paint.textSize = 64f * (size * 0.96f) / w
        canvas.drawText(number, size / 2f, 56f, paint)

        paint.textSize = 36f
        canvas.drawText(unit, size / 2f, 92f, paint)
        return bmp
    }

    override fun onDestroy() {
        job?.cancel()
        job = null
        scope.cancel()
        SpeedRepository.reset(false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.netspeedmeter.STOP"
        const val ACTION_REVIVE = "com.netspeedmeter.REVIVE"
        private const val PREFS = "prefs"
        private const val KEY_ENABLED = "enabled"

        fun setEnabled(context: android.content.Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, enabled).apply()
        }

        fun isEnabled(context: android.content.Context): Boolean =
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)
        private const val CHANNEL_ID = "speed_channel"
        private const val NOTIF_ID = 1
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (SpeedService.isEnabled(context)) {
            ContextCompat.startForegroundService(context, Intent(context, SpeedService::class.java))
        }
    }
}

@Composable
fun NetSpeedTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        UnitSettings.load(this)
        setContent {
            NetSpeedTheme { MainScreen() }
        }
    }
}

private fun startMeter(context: Context) {
    ContextCompat.startForegroundService(context, Intent(context, SpeedService::class.java))
}

private fun stopMeter(context: Context) {
    SpeedService.setEnabled(context, false)
    context.stopService(Intent(context, SpeedService::class.java))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val state by SpeedRepository.state.collectAsStateWithLifecycle()
    val cfg by UnitSettings.state.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startMeter(context) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(title = { Text("NetSpeedMeter") })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SpeedCard(
                    label = "↓ Göçürme",
                    bytes = state.down,
                    cfg = cfg,
                    container = MaterialTheme.colorScheme.primaryContainer,
                    content = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f)
                )
                SpeedCard(
                    label = "↑ Ýükleme",
                    bytes = state.up,
                    cfg = cfg,
                    container = MaterialTheme.colorScheme.tertiaryContainer,
                    content = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.weight(1f)
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Soňky 60 sekunt", style = MaterialTheme.typography.titleMedium)
                    SpeedGraph(
                        down = state.downHistory,
                        up = state.upHistory,
                        downColor = MaterialTheme.colorScheme.primary,
                        upColor = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                    )
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Jemi (sessiýa)", style = MaterialTheme.typography.titleMedium)
                    TotalsRow("Wi-Fi", state.totals.wifiDown, state.totals.wifiUp)
                    TotalsRow("Mobil", state.totals.mobDown, state.totals.mobUp)
                }
            }

            UnitSettingsCard(cfg)

            Button(
                onClick = {
                    if (state.running) {
                        stopMeter(context)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        startMeter(context)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                colors = if (state.running) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                } else ButtonDefaults.buttonColors()
            ) {
                Text(if (state.running) "Duruz" else "Başla", style = MaterialTheme.typography.titleMedium)
            }

            Column(Modifier.padding(bottom = 24.dp)) {}
        }
    }
}

@Composable
fun TotalsRow(label: String, down: Long, up: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("↓ ${formatMB(down)}", style = MaterialTheme.typography.titleLarge)
            Text("↑ ${formatMB(up)}", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
fun UnitSettingsCard(cfg: UnitSettings.Value) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Ölçeg birligi", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !cfg.bits,
                    onClick = { UnitSettings.setBits(context, false) },
                    label = { Text("Baýt (KB/s)") }
                )
                FilterChip(
                    selected = cfg.bits,
                    onClick = { UnitSettings.setBits(context, true) },
                    label = { Text("Bit (Kbps)") }
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Awto birlik (B → KB → MB)", modifier = Modifier.weight(1f))
                Switch(
                    checked = cfg.auto,
                    onCheckedChange = { UnitSettings.setAuto(context, it) }
                )
            }
        }
    }
}

@Composable
fun SpeedCard(
    label: String,
    bytes: Long,
    cfg: UnitSettings.Value,
    container: Color,
    content: Color,
    modifier: Modifier = Modifier,
) {
    val (value, unit) = formatSpeed(bytes, cfg)
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content)
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(value, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
            Text(unit, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
fun SpeedGraph(
    down: List<Long>,
    up: List<Long>,
    downColor: Color,
    upColor: Color,
    modifier: Modifier = Modifier,
) {
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val max = maxOf(down.maxOrNull() ?: 0L, up.maxOrNull() ?: 0L, 10_240L).toFloat()
        val step = size.width / (SpeedRepository.MAX_POINTS - 1)

        for (i in 0..3) {
            val y = size.height * i / 3f
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
        }

        fun line(list: List<Long>, color: Color) {
            if (list.size < 2) return
            val path = Path()
            list.forEachIndexed { i, v ->
                val x = size.width - (list.size - 1 - i) * step
                val y = size.height - (v / max) * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path,
                color,
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
        line(down, downColor)
        line(up, upColor)
    }
}
