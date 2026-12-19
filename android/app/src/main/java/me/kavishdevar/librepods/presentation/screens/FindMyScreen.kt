package me.kavishdevar.librepods.presentation.screens

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.PI
import kotlin.math.sin

object FindMyStorage {
    private const val PREFS = "mini_find_my"
    private const val KEY_LAT = "lat"
    private const val KEY_LNG = "lng"
    private const val KEY_TIME = "time"

    data class LastSeen(val lat: Double, val lng: Double, val timeMillis: Long)

    fun saveLastSeen(context: Context, lat: Double, lng: Double) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAT, lat.toString())
            .putString(KEY_LNG, lng.toString())
            .putLong(KEY_TIME, System.currentTimeMillis())
            .apply()
    }

    fun getLastSeen(context: Context): LastSeen? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lat = prefs.getString(KEY_LAT, null)?.toDoubleOrNull() ?: return null
        val lng = prefs.getString(KEY_LNG, null)?.toDoubleOrNull() ?: return null
        val time = prefs.getLong(KEY_TIME, 0L)
        return LastSeen(lat, lng, time)
    }

    @SuppressLint("MissingPermission")
    fun saveCurrentPhoneLocation(context: Context): LastSeen? {
        val hasFine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        val best: Location = providers
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time } ?: return null

        saveLastSeen(context, best.latitude, best.longitude)
        return LastSeen(best.latitude, best.longitude, System.currentTimeMillis())
    }

    fun openInMaps(context: Context, spot: LastSeen) {
        val uri = Uri.parse("geo:${spot.lat},${spot.lng}?q=${spot.lat},${spot.lng}(AirPods)")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}

suspend fun playLocatingChirpLoop() = withContext(Dispatchers.Default) {
    val sampleRate = 44100
    val pulseSamples = (sampleRate * 0.14).toInt()
    val gapSamples = (sampleRate * 0.12).toInt()
    val pcm = ShortArray(pulseSamples + gapSamples)

    for (i in 0 until pulseSamples) {
        val freq = 2200.0 + (i.toDouble() / pulseSamples) * 1100.0
        val sample = sin(2.0 * PI * freq * i / sampleRate)
        pcm[i] = (sample * Short.MAX_VALUE * 0.85).toInt().toShort()
    }

    val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setBufferSizeInBytes(pcm.size * 2)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    try {
        track.play()
        while (isActive) {
            track.write(pcm, 0, pcm.size)
        }
    } finally {
        runCatching {
            track.stop()
            track.release()
        }
    }
}

@Composable
fun FindMyScreen(onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isScanning by remember { mutableStateOf(false) }
    var rawRssi by remember { mutableStateOf<Int?>(null) }
    var smoothedRssi by remember { mutableStateOf<Float?>(null) }
    var isPlayingSound by remember { mutableStateOf(false) }
    var showEarWarning by remember { mutableStateOf(false) }
    var soundJob by remember { mutableStateOf<Job?>(null) }
    var lastSeen by remember { mutableStateOf(FindMyStorage.getLastSeen(context)) }
    var statusMessage by remember { mutableStateOf("Tap Start Radar to look nearby.") }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            isScanning = true
            statusMessage = "Scanning for nearby AirPods..."
        } else {
            statusMessage = "Bluetooth & Location permissions are needed for Find My."
        }
    }

    DisposableEffect(isScanning) {
        if (!isScanning) return@DisposableEffect onDispose {}

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = btManager.adapter?.bluetoothLeScanner
        if (scanner == null) {
            statusMessage = "Turn Bluetooth on first."
            isScanning = false
            return@DisposableEffect onDispose {}
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                rawRssi = result.rssi
                smoothedRssi = smoothedRssi?.let { it * 0.7f + result.rssi * 0.3f }
                    ?: result.rssi.toFloat()
            }
        }

        val filter = ScanFilter.Builder()
            .setManufacturerData(0x004C, byteArrayOf(0x07), byteArrayOf(0xFF.toByte()))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        runCatching { scanner.startScan(listOf(filter), settings, callback) }
            .onFailure {
                statusMessage = "Couldn't start scan: ${it.localizedMessage}"
                isScanning = false
            }

        onDispose {
            runCatching { scanner.stopScan(callback) }
        }
    }

    DisposableEffect(Unit) {
        onDispose { soundJob?.cancel() }
    }

    val strength = smoothedRssi?.let { ((it + 95f) / 60f).coerceIn(0f, 1f) } ?: 0f
    val animatedStrength by animateFloatAsState(strength, tween(250), label = "radar")

    val (proximityLabel, ringColor) = when {
        smoothedRssi == null -> "No signal yet" to Color.Gray
        smoothedRssi!! >= -55f -> "Right next to you!" to Color(0xFF22C55E)
        smoothedRssi!! >= -68f -> "Very close (same room)" to Color(0xFF84CC16)
        smoothedRssi!! >= -80f -> "Nearby" to Color(0xFFF59E0B)
        else -> "Far / weak signal" to Color(0xFFEF4444)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
            TextButton(onClick = onBack) { Text("← Back") }
        }

        Text("Find My AirPods", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(190.dp)) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val maxR = size.minDimension / 2f
                drawCircle(color = ringColor.copy(alpha = 0.16f), radius = maxR)
                drawCircle(color = ringColor.copy(alpha = 0.35f), radius = maxR * (0.25f + 0.75f * animatedStrength))
                drawCircle(color = ringColor, radius = 26f)
            }
            Text(
                text = rawRssi?.let { "$it dBm" } ?: "--",
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        Text(
            text = if (isScanning) proximityLabel else statusMessage,
            style = MaterialTheme.typography.titleMedium
        )

        Button(
            onClick = {
                if (isScanning) {
                    isScanning = false
                    statusMessage = "Radar paused."
                } else {
                    val allGranted = requiredPermissions.all {
                        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                    }
                    if (allGranted) {
                        smoothedRssi = null
                        rawRssi = null
                        isScanning = true
                    } else {
                        permissionLauncher.launch(requiredPermissions)
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isScanning) "Stop Radar" else "Start Radar")
        }

        OutlinedButton(
            onClick = {
                if (isPlayingSound) {
                    soundJob?.cancel()
                    isPlayingSound = false
                } else {
                    showEarWarning = true
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isPlayingSound) "Stop Sound" else "Play Loud Sound")
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

        Text("Last Seen Location", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        Text(
            text = lastSeen?.let {
                "Saved: ${DateFormat.getDateTimeInstance().format(Date(it.timeMillis))}"
            } ?: "No location saved yet.",
            style = MaterialTheme.typography.bodySmall
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = {
                    val saved = FindMyStorage.saveCurrentPhoneLocation(context)
                    if (saved != null) lastSeen = saved
                    else statusMessage = "Allow Location to save a pin."
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("Save Here")
            }
            Button(
                onClick = { lastSeen?.let { FindMyStorage.openInMaps(context, it) } },
                enabled = lastSeen != null,
                modifier = Modifier.weight(1f)
            ) {
                Text("Open Map")
            }
        }
    }

    if (showEarWarning) {
        AlertDialog(
            onDismissRequest = { showEarWarning = false },
            title = { Text("Ear safety check") },
            text = { Text("Make sure your AirPods are NOT in your ears before playing the locating sound.") },
            confirmButton = {
                TextButton(onClick = {
                    showEarWarning = false
                    isPlayingSound = true
                    soundJob = scope.launch {
                        try {
                            playLocatingChirpLoop()
                        } finally {
                            isPlayingSound = false
                        }
                    }
                }) { Text("Play Sound") }
            },
            dismissButton = {
                TextButton(onClick = { showEarWarning = false }) { Text("Cancel") }
            }
        )
    }
}
