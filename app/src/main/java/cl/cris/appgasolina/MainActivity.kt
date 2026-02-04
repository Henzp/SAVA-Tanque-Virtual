@file:Suppress(
    "ObsoleteSdkInt",
    "AssignedValueIsNeverRead"
)

package cl.cris.appgasolina

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import cl.cris.appgasolina.ui.theme.AppGasolinaTheme
import com.google.android.gms.location.*
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/* =========================
   CONFIGURACIÓN
   ========================= */

private const val MIN_TRIP_KM = 0.5

/* =========================
   HELPERS
   ========================= */

private fun hasLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

private fun needsLegacyWritePermission(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q // API 28 o menor

private fun hasLegacyWritePermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED

private fun distanceKm(
    lat1: Double, lon1: Double,
    lat2: Double, lon2: Double
): Double {
    val r = 6371.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) *
            cos(Math.toRadians(lat2)) *
            sin(dLon / 2).pow(2)
    return r * 2 * atan2(sqrt(a), sqrt(1 - a))
}

/* =========================
   ACTIVITY
   ========================= */

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppGasolinaTheme {
                AppRoot()
            }
        }
    }
}

/* =========================
   ROOT
   ========================= */

@Composable
fun AppRoot() {
    var showSettings by remember { mutableStateOf(false) }
    if (showSettings) {
        SettingsScreen(onBack = { showSettings = false })
    } else {
        Dashboard(onOpenSettings = { showSettings = true })
    }
}

/* =========================
   UI HELPERS
   ========================= */

@Composable
fun GlassCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = Color.White.copy(alpha = 0.88f)
        ),
        elevation = CardDefaults.cardElevation(8.dp),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

/* =========================
   DASHBOARD
   ========================= */

@Composable
fun Dashboard(onOpenSettings: () -> Unit) {

    val context = LocalContext.current
    val prefs = context.getSharedPreferences("app_gasolina_prefs", Context.MODE_PRIVATE)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var tankCapacity by remember { mutableFloatStateOf(prefs.getFloat("tankCapacity", 47f)) }
    var litersRemaining by remember { mutableFloatStateOf(prefs.getFloat("litersRemaining", 0f)) }
    var totalKm by remember { mutableDoubleStateOf(prefs.getFloat("totalKm", 0f).toDouble()) }
    var totalUsedLiters by remember { mutableDoubleStateOf(prefs.getFloat("totalUsedLiters", 0f).toDouble()) }
    var history by remember { mutableStateOf(prefs.getString("history", "") ?: "") }

    val avgConsumption = if (totalUsedLiters > 0) totalKm / totalUsedLiters else 0.0
    val autonomyKm = if (avgConsumption > 0) litersRemaining * avgConsumption else 0.0
    val tripsCount = history.lines().count { it.contains("km/L") }

    var tripActive by remember { mutableStateOf(false) }
    var tripKmStart by remember { mutableDoubleStateOf(0.0) }
    var tripLitersStart by remember { mutableFloatStateOf(0f) }
    var litersInput by remember { mutableStateOf("") }

    val percentRaw = if (tankCapacity > 0f) litersRemaining / tankCapacity else 0f

    val percentAnim by animateFloatAsState(
        targetValue = percentRaw.coerceIn(0f, 1f),
        label = "tankPercent"
    )

    val tankColor by animateColorAsState(
        targetValue = when {
            percentRaw > 0.6f -> Color(0xFF4CAF50)
            percentRaw > 0.3f -> Color(0xFFFFC107)
            else -> Color(0xFFF44336)
        },
        label = "tankColor"
    )

    val tankStatus = when {
        percentRaw > 0.8f -> "Lleno"
        percentRaw > 0.4f -> "Normal"
        percentRaw > 0.2f -> "Reserva"
        else -> "Crítico"
    }

    val fusedClient = remember { LocationServices.getFusedLocationProviderClient(context) }
    var lastLat by remember { mutableStateOf<Double?>(null) }
    var lastLng by remember { mutableStateOf<Double?>(null) }

    var hasPerm by remember { mutableStateOf(hasLocationPermission(context)) }
    val locationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPerm = granted
        scope.launch {
            snackbarHostState.showSnackbar(
                if (granted) "✅ Permiso de ubicación concedido"
                else "⚠️ Sin permiso de ubicación, no se puede medir el viaje"
            )
        }
    }

    val locationCallback = remember {
        object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (loc in result.locations) {
                    if (!tripActive || loc.accuracy > 200f) continue
                    if (lastLat != null && lastLng != null && avgConsumption > 0) {
                        val d = distanceKm(lastLat!!, lastLng!!, loc.latitude, loc.longitude)
                        if (d in 0.001..2.0) {
                            totalKm += d
                            val used = d / avgConsumption
                            litersRemaining = (litersRemaining - used.toFloat()).coerceAtLeast(0f)
                            totalUsedLiters += used
                        }
                    }
                    lastLat = loc.latitude
                    lastLng = loc.longitude
                }
            }
        }
    }

    LaunchedEffect(litersRemaining, totalKm, totalUsedLiters, history, tankCapacity) {
        prefs.edit {
            putFloat("tankCapacity", tankCapacity)
            putFloat("litersRemaining", litersRemaining)
            putFloat("totalKm", totalKm.toFloat())
            putFloat("totalUsedLiters", totalUsedLiters.toFloat())
            putString("history", history)
        }
    }

    val tripConsumptions = history.lines().mapNotNull {
        Regex("""([\d.,]+)\s*km/L""")
            .find(it)?.groupValues?.get(1)
            ?.replace(",", ".")?.toDoubleOrNull()
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->

        Box(Modifier.fillMaxSize()) {

            Image(
                painter = painterResource(R.drawable.ic_saveiro_bg),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )

            Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.15f))
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {

                GlassCard {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("⛽ SAVA", style = MaterialTheme.typography.headlineLarge)
                            Text(
                                if (tripActive) "🟢 Viaje en curso" else "🔴 Viaje detenido",
                                color = if (tripActive) Color(0xFF2E7D32) else Color.Gray
                            )
                        }
                        IconButton(onClick = onOpenSettings) { Text("⚙") }
                    }

                    if (!hasPerm) {
                        Spacer(Modifier.height(10.dp))
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { locationPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
                        ) {
                            Text("📍 Dar permiso de ubicación")
                        }
                    }
                }

                /* ===== ESTADO DEL TANQUE ===== */
                GlassCard {

                    Text("Estado del tanque", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))

                    LinearProgressIndicator(
                        progress = { percentAnim },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(12.dp),
                        color = tankColor,
                        trackColor = Color.LightGray.copy(alpha = 0.4f)
                    )

                    Spacer(Modifier.height(10.dp))

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("⛽ ${"%.1f".format(litersRemaining)} / ${tankCapacity.toInt()} L")
                        Text(
                            "${(percentRaw * 100).toInt()}% • $tankStatus",
                            color = tankColor
                        )
                    }

                    Spacer(Modifier.height(6.dp))
                    Text("📊 Consumo promedio: ${"%.2f".format(avgConsumption)} km/L")
                    Text("📍 Km acumulados: ${"%.1f".format(totalKm)} km")
                    Text("🛣 Autonomía estimada: ${autonomyKm.toInt()} km")
                    Text("🧠 Base: $tripsCount viajes")

                    if (percentRaw <= 0.2f) {
                        Spacer(Modifier.height(6.dp))
                        Text("⚠️ Nivel bajo de combustible", color = Color(0xFFD32F2F))
                    }
                }

                /* ===== CARGAR BENCINA ===== */
                GlassCard {
                    OutlinedTextField(
                        value = litersInput,
                        onValueChange = { litersInput = it },
                        label = { Text("Litros cargados") },
                        singleLine = true,
                        enabled = !tripActive,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        enabled = !tripActive,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val v = litersInput.replace(",", ".").toFloatOrNull()
                            if (v != null && v > 0f) {
                                litersRemaining = (litersRemaining + v).coerceAtMost(tankCapacity)
                                litersInput = ""
                                scope.launch {
                                    snackbarHostState.showSnackbar("⛽ Bencina cargada: $v L")
                                }
                            } else {
                                scope.launch { snackbarHostState.showSnackbar("⚠️ Ingresa un número válido") }
                            }
                        }
                    ) { Text("Cargar bencina") }
                }

                /* ===== VIAJE ===== */
                GlassCard {
                    if (!tripActive) {
                        Button(
                            enabled = hasPerm,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                tripActive = true
                                tripKmStart = totalKm
                                tripLitersStart = litersRemaining
                                lastLat = null
                                lastLng = null

                                val req = LocationRequest.Builder(
                                    Priority.PRIORITY_HIGH_ACCURACY, 3000L
                                ).setMinUpdateDistanceMeters(10f).build()

                                startLocationUpdatesSafe(context, fusedClient, req, locationCallback)

                                scope.launch { snackbarHostState.showSnackbar("▶️ Viaje iniciado") }
                            }
                        ) { Text("▶ Iniciar viaje") }
                    } else {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            onClick = {
                                fusedClient.removeLocationUpdates(locationCallback)

                                val kmTrip = totalKm - tripKmStart
                                val usedLiters = tripLitersStart - litersRemaining

                                if (kmTrip >= MIN_TRIP_KM && usedLiters > 0) {
                                    val cons = kmTrip / usedLiters
                                    val date = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date())
                                    history += "\n$date • ${"%.1f".format(kmTrip)} km • ${"%.2f".format(cons)} km/L"

                                    scope.launch { snackbarHostState.showSnackbar("✅ Viaje guardado") }
                                } else {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("⚠️ Viaje demasiado corto (mínimo $MIN_TRIP_KM km)")
                                    }
                                }
                                tripActive = false
                            }
                        ) { Text("⏹ Finalizar viaje") }
                    }
                }

                /* ===== GRÁFICO ===== */
                GlassCard {
                    Text("Gráfico por viaje")
                    ConsumptionChart(tripConsumptions)
                }

                /* ===== HISTORIAL ===== */
                GlassCard {
                    Text("Historial")
                    if (history.isBlank()) Text("Sin viajes")
                    else history.trim().lines().takeLast(10).forEach { Text(it) }
                }
            }
        }
    }
}

/* =========================
   GRÁFICO MEJORADO
   ========================= */

@Composable
fun ConsumptionChart(values: List<Double>) {
    if (values.size < 2) {
        Text("Aún no hay datos suficientes")
        return
    }

    val max = values.maxOrNull() ?: return
    val min = values.minOrNull() ?: return
    val avg = values.average()
    val range = (max - min).takeIf { it > 0 } ?: 1.0

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(160.dp)
    ) {
        val stepX = size.width / (values.size - 1)

        val points = values.mapIndexed { i, v ->
            Offset(
                i * stepX,
                size.height - (((v - min) / range) * size.height).toFloat()
            )
        }

        // Área sombreada
        val areaPath = Path().apply {
            moveTo(points.first().x, size.height)
            points.forEach { lineTo(it.x, it.y) }
            lineTo(points.last().x, size.height)
            close()
        }

        drawPath(
            path = areaPath,
            brush = Brush.verticalGradient(
                listOf(Color(0xFFE53935).copy(alpha = 0.35f), Color.Transparent)
            )
        )

        // Línea principal roja
        for (i in 0 until points.size - 1) {
            drawLine(
                color = Color(0xFFE53935),
                start = points[i],
                end = points[i + 1],
                strokeWidth = 4f
            )
        }

        // Puntos
        points.forEach {
            drawCircle(Color.White, 6f, it)
            drawCircle(Color(0xFFE53935), 4f, it)
        }

        // Línea promedio punteada
        val avgY = size.height - (((avg - min) / range) * size.height).toFloat()
        drawLine(
            color = Color.Gray,
            start = Offset(0f, avgY),
            end = Offset(size.width, avgY),
            strokeWidth = 2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f))
        )
    }
}

/* =========================
   LOCATION SAFE
   ========================= */

@SuppressLint("MissingPermission")
private fun startLocationUpdatesSafe(
    context: Context,
    client: FusedLocationProviderClient,
    request: LocationRequest,
    callback: LocationCallback
) {
    if (!hasLocationPermission(context)) return
    client.requestLocationUpdates(request, callback, Looper.getMainLooper())
}

/* =========================
   SETTINGS
   ========================= */

@Composable
fun SettingsScreen(onBack: () -> Unit) {

    val context = LocalContext.current
    val prefs = context.getSharedPreferences("app_gasolina_prefs", Context.MODE_PRIVATE)

    val legacyWriteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            context,
            if (granted) "✅ Permiso concedido para guardar en Descargas"
            else "⚠️ Sin permiso no se puede guardar en Descargas (Android antiguo)",
            Toast.LENGTH_SHORT
        ).show()
    }

    Box(Modifier.fillMaxSize()) {

        Image(
            painter = painterResource(R.drawable.ic_saveiro_bg),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )

        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.15f))
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            GlassCard {
                Text("⚙ Ajustes", style = MaterialTheme.typography.headlineLarge)
            }

            /* ===== EXPORTAR A DOWNLOADS ===== */
            GlassCard {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val history = prefs.getString("history", "") ?: ""

                        if (needsLegacyWritePermission() && !hasLegacyWritePermission(context)) {
                            legacyWriteLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            return@Button
                        }

                        val ok = exportHistoryToDownloads(context, history)
                        Toast.makeText(
                            context,
                            if (ok) "📥 Historial guardado en Descargas"
                            else "⚠️ No hay historial para exportar",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Text("📥 Exportar historial a Descargas")
                }
            }

            /* ===== EXPORTAR + COMPARTIR ===== */
            GlassCard {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val history = prefs.getString("history", "") ?: ""
                        val ok = exportAndShareHistory(context, history)

                        Toast.makeText(
                            context,
                            if (ok) "📤 Historial exportado y listo para compartir"
                            else "⚠️ No hay historial para exportar",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Text("📤 Exportar historial (CSV)")
                }
            }

            /* ===== BORRAR ===== */
            GlassCard {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        prefs.edit { clear() }
                        onBack()
                    }
                ) {
                    Text("🗑 Eliminar historial y km")
                }
            }

            GlassCard {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onBack
                ) {
                    Text("⬅ Volver")
                }
            }
        }
    }
}

/* =========================
   EXPORT CSV A DOWNLOADS (API 26+)
   ========================= */

@SuppressLint("InlinedApi")
private fun exportHistoryToDownloads(context: Context, history: String): Boolean {
    if (history.isBlank()) return false

    val date = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
    val fileName = "SAVA_historial_$date.csv"
    val csvText = "Fecha,Km,Consumo\n" + history.replace(" • ", ",")

    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // Android 10+ (API 29+): MediaStore con RELATIVE_PATH (Descargas)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }

        val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return false

        resolver.openOutputStream(uri)?.use { out ->
            out.write(csvText.toByteArray())
        } ?: return false

        true
    } else {
        // Android 9 o menor (API 28-): escribir directo en carpeta Descargas
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()

        val file = File(downloadsDir, fileName)
        file.writeText(csvText)

        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("text/csv"), null)
        true
    }
}

/* =========================
   EXPORT + SHARE CSV
   ========================= */

private fun exportAndShareHistory(context: Context, history: String): Boolean {
    if (history.isBlank()) return false

    val file = File(context.filesDir, "historial_gasolina.csv")
    file.writeText("Fecha,Km,Consumo\n" + history.replace(" • ", ","))

    val uri: Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )

    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    context.startActivity(Intent.createChooser(intent, "Compartir historial CSV"))
    return true
}
