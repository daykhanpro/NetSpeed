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
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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

object SpeedRepository {
    const val MAX_POINTS = 60

    data class State(
        val running: Boolean = false,
        val down: Long = 0,
        val up: Long = 0,
        val totalDown: Long = 0,
        val totalUp: Long = 0,
        val downHistory: List<Long> = emptyList(),
        val upHistory: List<Long> = emptyList(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun reset(running: Boolean) {
        _state.value = State(running = running)
    }

    fun update(down: Long, up: Long, totalDown: Long, totalUp: Long) {
        _state.update {
            it.copy(
                down = down,
                up = up,
                totalDown = totalDown,
                totalUp = totalUp,
                downHistory = (it.downHistory + down).takeLast(MAX_POINTS),
                upHistory = (it.upHistory + up).takeLast(MAX_POINTS),
            )
        }
    }
}

fun formatSpeed(bytesPerSec: Long): Pair<String, String> = when {
    bytesPerSec < 1024L -> bytesPerSec.toString() to "B/s"
    bytesPerSec < 1024L * 1024L ->
        String.format(Locale.US, "%.1f", bytesPerSec / 1024.0) to "KB/s"
    else -> String.format(Locale.US, "%.2f", bytesPerSec / 1048576.0) to "MB/s"
}

fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
}

/** Status bar belgisi üçin gysga san + birlik (mysal: "1.2" / "M"). */
fun iconParts(bytesPerSec: Long): Pair<String, String> {
    val (value, unit) = when {
        bytesPerSec < 1000L -> bytesPerSec.toDouble() to "B"
        bytesPerSec < 1000L * 1024L -> bytesPerSec / 1024.0 to "K"
        else -> bytesPerSec / 1048576.0 to "M"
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
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(0, 0, 0, 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        if (job == null) {
            SpeedRepository.reset(true)
            job = scope.launch { measureLoop() }
        }
        return START_STICKY
    }

    private suspend fun measureLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        var lastRx = TrafficStats.getTotalRxBytes()
        var lastTx = TrafficStats.getTotalTxBytes()
        var lastTime = SystemClock.elapsedRealtime()
        var sumDown = 0L
        var sumUp = 0L

        while (currentCoroutineContext().isActive) {
            delay(1000)
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            val now = SystemClock.elapsedRealtime()
            val seconds = ((now - lastTime) / 1000.0).coerceAtLeast(0.001)

            val dRx = (rx - lastRx).coerceAtLeast(0)
            val dTx = (tx - lastTx).coerceAtLeast(0)
            sumDown += dRx
            sumUp += dTx

            val down = (dRx / seconds).toLong()
            val up = (dTx / seconds).toLong()

            lastRx = rx
            lastTx = tx
            lastTime = now

            SpeedRepository.update(down, up, sumDown, sumUp)
            nm.notify(NOTIF_ID, buildNotification(down, up, sumDown, sumUp))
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

    private fun buildNotification(down: Long, up: Long, totalDown: Long, totalUp: Long): Notification {
        val (dv, du) = formatSpeed(down)
        val (uv, uu) = formatSpeed(up)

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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setDeleteIntent(reviveIntent)
            .setSmallIcon(IconCompat.createWithBitmap(speedIcon(down)))
            .setContentTitle("↓ $dv $du    ↑ $uv $uu")
            .setContentText("Jemi: ↓ ${formatBytes(totalDown)}   ↑ ${formatBytes(totalUp)}")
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
    private fun speedIcon(bytesPerSec: Long): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val (number, unit) = iconParts(bytesPerSec)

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
                    container = MaterialTheme.colorScheme.primaryContainer,
                    content = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f)
                )
                SpeedCard(
                    label = "↑ Ýükleme",
                    bytes = state.up,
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("↓ ${formatBytes(state.totalDown)}", style = MaterialTheme.typography.titleLarge)
                        Text("↑ ${formatBytes(state.totalUp)}", style = MaterialTheme.typography.titleLarge)
                    }
                }
            }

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
fun SpeedCard(
    label: String,
    bytes: Long,
    container: Color,
    content: Color,
    modifier: Modifier = Modifier,
) {
    val (value, unit) = formatSpeed(bytes)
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
