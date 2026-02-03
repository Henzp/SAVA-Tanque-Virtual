package cl.cris.appgasolina

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import cl.cris.appgasolina.ui.theme.AppGasolinaTheme
import com.google.android.gms.location.*
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/* =========================
   HELPERS
   ========================= */

private fun hasLocationPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.ACCESS_FINE_LOCATION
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
    var totalUsedLiters by remember {
        mutableDoubleStateOf(prefs.getFloat("totalUsedLiters", 0f).toDouble())
    }
    var history by remember { mutableStateOf(prefs.getString("history", "") ?: "") }

    val avgConsumption =
        if (totalUsedLiters > 0) totalKm / totalUsedLiters else 0.0

    val autonomyKm =
        if (avgConsumption > 0) litersRemaining * avgConsumption else 0.0

    /* ---------- VIAJE ---------- */

    var tripActive by remember { mutableStateOf(false) }
    var tripKmStart by remember { mutableDoubleStateOf(0.0) }
    var tripLitersStart by remember { mutableFloatStateOf(0f) }
    var litersInput by remember { mutableStateOf("") }

    val fusedClient = remember { LocationServices.getFusedLocationProviderClient(context) }
    var lastLat by remember { mutableStateOf<Double?>(null) }
    var lastLng by remember { mutableStateOf<Double?>(null) }

    var hasPerm by remember { mutableStateOf(hasLocationPermission(context)) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { hasPerm = it }

    /* ---------- LOCATION CALLBACK ---------- */

    val locationCallback = remember {
        object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (loc in result.locations) {
                    if (!tripActive || loc.accuracy > 200f) continue

                    if (lastLat != null && lastLng != null) {
                        val d = distanceKm(
                            lastLat!!,
                            lastLng!!,
                            loc.latitude,
                            loc.longitude
                        )

                        if (d in 0.001..2.0) {
                            totalKm += d

                            if (avgConsumption > 0) {
                                val usedLiters = d / avgConsumption
                                litersRemaining =
                                    (litersRemaining - usedLiters.toFloat())
                                        .coerceAtLeast(0f)
                                totalUsedLiters += usedLiters
                            }
                        }
                    }

                    lastLat = loc.latitude
                    lastLng = loc.longitude
                }
            }
        }
    }

    /* ---------- PERSISTENCIA ---------- */

    LaunchedEffect(litersRemaining, totalKm, totalUsedLiters, history) {
        prefs.edit()
            .putFloat("litersRemaining", litersRemaining)
            .putFloat("totalKm", totalKm.toFloat())
            .putFloat("totalUsedLiters", totalUsedLiters.toFloat())
            .putString("history", history)
            .apply()
    }

    /* ---------- DATOS GRÁFICO ---------- */

    val tripConsumptions = history.lines().mapNotNull {
        Regex("""([\d.]+)\s*km/L""").find(it)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    /* ================= UI ================= */

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("SAVA – Tanque virtual", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        if (tripActive) "🟢 Viaje en curso"
                        else "🔴 Viaje detenido",
                        color = if (tripActive) Color(0xFF2E7D32) else Color.Gray
                    )
                }
                TextButton(onClick = onOpenSettings) { Text("⚙ Ajustes") }
            }

            OutlinedTextField(
                value = litersInput,
                onValueChange = { litersInput = it },
                label = { Text("Litros cargados") },
                singleLine = true
            )

            Button(onClick = {
                val v = litersInput.replace(",", ".").toFloatOrNull()
                if (v != null && v > 0f) {
                    litersRemaining =
                        (litersRemaining + v).coerceAtMost(tankCapacity)
                    litersInput = ""

                    scope.launch {
                        snackbarHostState.showSnackbar("⛽ Bencina cargada: ${v} L")
                    }
                }
            }) { Text("Cargar bencina") }

            HorizontalDivider()

            if (!hasPerm) {
                Button(onClick = { permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }) {
                    Text("Permitir ubicación")
                }
            }

            if (!tripActive) {
                Button(enabled = hasPerm, onClick = {
                    tripActive = true
                    tripKmStart = totalKm
                    tripLitersStart = litersRemaining
                    lastLat = null
                    lastLng = null

                    val req = LocationRequest.Builder(
                        Priority.PRIORITY_HIGH_ACCURACY, 3000L
                    ).setMinUpdateDistanceMeters(10f).build()

                    startLocationUpdatesSafe(context, fusedClient, req, locationCallback)

                    scope.launch {
                        snackbarHostState.showSnackbar("▶️ Viaje iniciado")
                    }
                }) { Text("▶ Iniciar viaje") }
            } else {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        fusedClient.removeLocationUpdates(locationCallback)

                        val kmTrip = totalKm - tripKmStart
                        val usedLiters = tripLitersStart - litersRemaining

                        if (kmTrip > 0) {
                            val litersUsedForLearning =
                                if (usedLiters > 0) usedLiters else tripLitersStart

                            val cons = kmTrip / litersUsedForLearning
                            totalUsedLiters += litersUsedForLearning

                            val date =
                                SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date())
                            history +=
                                "\n$date • ${"%.1f".format(kmTrip)} km • ${"%.2f".format(cons)} km/L"

                            scope.launch {
                                snackbarHostState.showSnackbar(
                                    "⏹ Viaje guardado: ${"%.1f".format(kmTrip)} km – ${"%.2f".format(cons)} km/L"
                                )
                            }
                        }

                        tripActive = false
                    }
                ) { Text("⏹ Finalizar viaje") }
            }

            HorizontalDivider()

            Text("Km totales: ${"%.2f".format(totalKm)}")
            Text("Litros: ${"%.1f".format(litersRemaining)} / ${"%.0f".format(tankCapacity)} L")
            Text("Consumo promedio: ${"%.2f".format(avgConsumption)} km/L")
            Text("Autonomía: ${"%.0f".format(autonomyKm)} km")

            HorizontalDivider()
            Text("Gráfico por viaje")
            ConsumptionChart(tripConsumptions)

            HorizontalDivider()
            Text("Historial")
            if (history.isBlank()) Text("Sin viajes")
            else history.trim().lines().takeLast(10).forEach { Text(it) }
        }
    }
}

/* =========================
   GRÁFICO
   ========================= */

@Composable
fun ConsumptionChart(values: List<Double>) {
    if (values.size < 2) {
        Text("Aún no hay datos suficientes")
        return
    }

    val max = values.maxOrNull() ?: return
    val min = values.minOrNull() ?: return
    val range = (max - min).takeIf { it > 0 } ?: 1.0

    Canvas(
        modifier = Modifier.fillMaxWidth().height(160.dp)
    ) {
        val stepX = size.width / (values.size - 1)
        val points = values.mapIndexed { i, v ->
            Offset(i * stepX, size.height - (((v - min) / range) * size.height).toFloat())
        }

        for (i in 0 until points.size - 1) {
            drawLine(Color(0xFF3F51B5), points[i], points[i + 1], 4f)
        }
        points.forEach { drawCircle(Color(0xFF3F51B5), 6f, it) }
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

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Ajustes", style = MaterialTheme.typography.headlineMedium)

        Button(onClick = {
            exportHistory(context, prefs.getString("history", "") ?: "")
        }) { Text("Exportar historial (CSV)") }

        Button(
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            onClick = {
                prefs.edit().clear().apply()
                onBack()
            }
        ) { Text("Eliminar historial y km") }

        TextButton(onClick = onBack) { Text("Volver") }
    }
}

/* =========================
   EXPORT CSV
   ========================= */

private fun exportHistory(context: Context, history: String) {
    if (history.isBlank()) return
    val file = File(context.filesDir, "historial_gasolina.csv")
    file.writeText("Fecha,Km,Consumo\n" + history.replace(" • ", ","))
}
