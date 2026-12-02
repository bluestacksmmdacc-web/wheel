package com.example.phonewheel

import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sign

// ---------- Settings (persisted) ----------
class Settings(private val p: SharedPreferences) {
    var ip by mutableStateOf(p.getString("ip", "192.168.1.100")!!)
    var port by mutableStateOf(p.getString("port", "5005")!!)
    var range by mutableFloatStateOf(p.getFloat("range", 90f))          // degrees to full lock
    var steerSens by mutableFloatStateOf(p.getFloat("steerSens", 1f))
    var pedalSens by mutableFloatStateOf(p.getFloat("pedalSens", 1f))
    var deadzone by mutableFloatStateOf(p.getFloat("deadzone", 2f))     // degrees
    var smooth by mutableFloatStateOf(p.getFloat("smooth", 0.35f))      // 0.05 = very smooth, 1 = raw
    var invert by mutableStateOf(p.getBoolean("invert", false))

    fun save() = p.edit()
        .putString("ip", ip).putString("port", port)
        .putFloat("range", range).putFloat("steerSens", steerSens)
        .putFloat("pedalSens", pedalSens).putFloat("deadzone", deadzone)
        .putFloat("smooth", smooth).putBoolean("invert", invert).apply()
}

// Button bits: 0=Reverse, 1=GearUp, 2=GearDown, 3=Lights
const val BTN_R = 1
const val BTN_UP = 2
const val BTN_DOWN = 4
const val BTN_LIGHTS = 8

class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var settings: Settings
    private lateinit var sm: SensorManager

    private var lastAngle = 0f          // raw angle (deg), used for calibration
    private var zero = 0f
    private var steerFiltered = 0f
    private val rot = FloatArray(9)

    @Volatile private var steer = 0f    // -1..1
    @Volatile private var gas = 0f
    @Volatile private var brake = 0f
    @Volatile private var buttons = 0

    private var angleDeg by mutableFloatStateOf(0f)
    private var connected by mutableStateOf(false)
    private var status by mutableStateOf("قطع")
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(getSharedPreferences("wheel", Context.MODE_PRIVATE))
        sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        zero = getSharedPreferences("wheel", Context.MODE_PRIVATE).getFloat("zero", 0f)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                WheelScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (s != null) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        else status = "سنسور چرخش وجود ندارد"
    }

    override fun onPause() {
        super.onPause()
        sm.unregisterListener(this)
        stopSending()
    }

    // ---------- Steering ----------
    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        // جهت «بالا»ی دنیا در دستگاه مختصات گوشی = سطر سوم ماتریس
        val raw = Math.toDegrees(atan2(rot[7].toDouble(), rot[6].toDouble())).toFloat()
        lastAngle = raw

        var rel = raw - zero
        while (rel > 180f) rel -= 360f
        while (rel < -180f) rel += 360f
        if (settings.invert) rel = -rel

        val dz = settings.deadzone
        rel = if (abs(rel) < dz) 0f else sign(rel) * (abs(rel) - dz)

        val target = (rel * settings.steerSens / settings.range).coerceIn(-1f, 1f)
        steerFiltered += (target - steerFiltered) * settings.smooth
        steer = steerFiltered
        angleDeg = steerFiltered * settings.range
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun calibrate() {
        zero = lastAngle
        getSharedPreferences("wheel", Context.MODE_PRIVATE).edit().putFloat("zero", zero).apply()
        steerFiltered = 0f
    }

    // ---------- Networking ----------
    private fun startSending() {
        settings.save()
        job = lifecycleScope.launch(Dispatchers.IO) {
            try {
                val addr = InetAddress.getByName(settings.ip.trim())
                val port = settings.port.trim().toInt()
                DatagramSocket().use { sock ->
                    withContext(Dispatchers.Main) { connected = true; status = "متصل" }
                    while (isActive) {
                        val g = gas.coerceIn(0f, 1f).pow(1f / settings.pedalSens)
                        val b = brake.coerceIn(0f, 1f).pow(1f / settings.pedalSens)
                        val msg = String.format(Locale.US, "%.4f,%.4f,%.4f,%d", steer, g, b, buttons)
                            .toByteArray()
                        sock.send(DatagramPacket(msg, msg.size, addr, port))
                        delay(8) // ~120 Hz
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                withContext(Dispatchers.Main) { status = "خطا: ${ex.message}" }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { connected = false }
            }
        }
    }

    private fun stopSending() {
        job?.cancel(); job = null
        connected = false
        if (!status.startsWith("خطا")) status = "قطع"
    }

    private fun setBtn(bit: Int, on: Boolean) {
        buttons = if (on) buttons or bit else buttons and bit.inv()
    }

    // ---------- UI ----------
    @Composable
    fun WheelScreen() {
        var showSettings by remember { mutableStateOf(false) }

        Row(
            Modifier.fillMaxSize().background(Color(0xFF0B0B0C)).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Pedal("ترمز", Color(0xFFE5484D), Modifier.weight(1.2f).fillMaxHeight()) { brake = it }

            Column(
                Modifier.weight(2f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "%.0f°".format(Locale.US, angleDeg),
                    fontSize = 56.sp, fontWeight = FontWeight.Bold, color = Color.White
                )
                SteerBar(Modifier.fillMaxWidth().height(14.dp))
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HoldButton("−", Modifier.weight(1f).fillMaxHeight()) { setBtn(BTN_DOWN, it) }
                    HoldButton("+", Modifier.weight(1f).fillMaxHeight()) { setBtn(BTN_UP, it) }
                }
                Row(Modifier.weight(0.8f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HoldButton("R", Modifier.weight(1f).fillMaxHeight()) { setBtn(BTN_R, it) }
                    HoldButton("چراغ", Modifier.weight(1f).fillMaxHeight()) { setBtn(BTN_LIGHTS, it) }
                }
                Row(Modifier.weight(0.7f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { if (connected) stopSending() else startSending() },
                        modifier = Modifier.weight(2f).fillMaxHeight(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (connected) Color(0xFF2E7D32) else Color(0xFF333336)
                        )
                    ) { Text(if (connected) "قطع اتصال" else "اتصال", fontSize = 18.sp) }
                    OutlinedButton(onClick = { calibrate() }, Modifier.weight(1f).fillMaxHeight()) { Text("صفر") }
                    OutlinedButton(onClick = { showSettings = true }, Modifier.weight(1f).fillMaxHeight()) { Text("⚙") }
                }
                Text(status, color = Color.Gray, fontSize = 13.sp)
            }

            Pedal("گاز", Color(0xFF30A46C), Modifier.weight(1.2f).fillMaxHeight()) { gas = it }
        }

        if (showSettings) SettingsDialog { settings.save(); showSettings = false }
    }

    @Composable
    fun SteerBar(modifier: Modifier) {
        BoxWithConstraints(modifier.clip(RoundedCornerShape(7.dp)).background(Color(0xFF1C1C1E))) {
            val half = maxWidth / 2
            val w = half * abs(steer).coerceIn(0f, 1f)
            Box(
                Modifier.height(14.dp).width(w)
                    .offset(x = if (steer >= 0) half else half - w)
                    .background(Color(0xFF3E9BFF))
            )
        }
    }

    @Composable
    fun Pedal(label: String, color: Color, modifier: Modifier, onChange: (Float) -> Unit) {
        var v by remember { mutableFloatStateOf(0f) }
        Box(
            modifier
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFF1C1C1E))
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        fun upd(y: Float) {
                            v = (1f - y / size.height).coerceIn(0f, 1f)
                            onChange(v)
                        }
                        upd(down.position.y)
                        do {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id }
                            if (c != null) { upd(c.position.y); c.consume() }
                        } while (ev.changes.any { it.id == down.id && it.pressed })
                        v = 0f; onChange(0f)   // بازگشت خودکار به صفر
                    }
                }
        ) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .fillMaxHeight(v).background(color)
            )
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("${(v * 100).toInt()}%", fontSize = 18.sp, color = Color.White.copy(alpha = 0.8f))
            }
        }
    }

    @Composable
    fun HoldButton(label: String, modifier: Modifier, onState: (Boolean) -> Unit) {
        var pressed by remember { mutableStateOf(false) }
        Box(
            modifier
                .clip(RoundedCornerShape(20.dp))
                .background(if (pressed) Color(0xFF3E9BFF) else Color(0xFF1C1C1E))
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        pressed = true; onState(true)
                        tryAwaitRelease()
                        pressed = false; onState(false)
                    })
                },
            contentAlignment = Alignment.Center
        ) { Text(label, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White) }
    }

    @Composable
    fun SettingsDialog(onClose: () -> Unit) {
        AlertDialog(
            onDismissRequest = onClose,
            confirmButton = { TextButton(onClick = onClose) { Text("تأیید") } },
            title = { Text("تنظیمات") },
            text = {
                Column(
                    Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            settings.ip, { settings.ip = it }, Modifier.weight(2f),
                            label = { Text("IP کامپیوتر") }, singleLine = true
                        )
                        OutlinedTextField(
                            settings.port, { settings.port = it }, Modifier.weight(1f),
                            label = { Text("پورت") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                    SliderRow("محدودهٔ چرخش", settings.range, 30f..270f, "%.0f°") { settings.range = it }
                    SliderRow("حساسیت فرمان", settings.steerSens, 0.5f..2.5f, "%.2f") { settings.steerSens = it }
                    SliderRow("حساسیت پدال", settings.pedalSens, 0.5f..2.5f, "%.2f") { settings.pedalSens = it }
                    SliderRow("ناحیهٔ مرده", settings.deadzone, 0f..10f, "%.1f°") { settings.deadzone = it }
                    SliderRow("نرمی (کمتر = نرم‌تر)", settings.smooth, 0.05f..1f, "%.2f") { settings.smooth = it }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("معکوس کردن فرمان", Modifier.weight(1f))
                        Switch(settings.invert, { settings.invert = it })
                    }
                }
            }
        )
    }

    @Composable
    fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, fmt: String, onChange: (Float) -> Unit) {
        Column {
            Text("$label: ${fmt.format(Locale.US, value)}", fontSize = 13.sp)
            Slider(value, onChange, valueRange = range)
        }
    }
}
