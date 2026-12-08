package com.example.safestreamchat

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.safestreamchat.overlay.SafeChatOverlayService
import com.example.safestreamchat.security.SafeNetworkClient
import com.example.safestreamchat.security.SecurityGuards
import kotlin.math.round

data class OverlayProfile(
    val w: Float,
    val h: Float,
    val x: Float,
    val y: Float
)

class MainActivity : ComponentActivity() {

    companion object {
        var sessionPortProfile = OverlayProfile(0.85f, 0.28f, 0.08f, 0.08f)
        var sessionLandProfile = OverlayProfile(0.42f, 0.40f, 0.04f, 0.90f)
        var sessionTextSizeSp = SafeChatOverlayService.DEFAULT_TEXT_SIZE_SP
        var sessionVpnKillSwitch = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(Intent())
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setIntent(Intent())
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        SafeNetworkClient.init(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SafeChatMainScreen(
                        onSendOverlayCommand = { platform, targetId, vpnOnly, textSizeSp, portProf, landProf, isTest, testLandscape ->
                            launchSafeOverlay(platform, targetId, vpnOnly, textSizeSp, portProf, landProf, isTest, testLandscape)
                        },
                        onRequestPermissions = {
                            requestOverlayAndBatteryPermissions()
                        }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun requestOverlayAndBatteryPermissions() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun launchSafeOverlay(
        platform: String,
        targetId: String,
        vpnOnly: Boolean,
        textSizeSp: Float,
        portProf: OverlayProfile,
        landProf: OverlayProfile,
        isTest: Boolean,
        testLandscape: Boolean
    ) {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayAndBatteryPermissions()
            return
        }

        SafeNetworkClient.requireActiveVpn = vpnOnly
        val safeSize = if (textSizeSp.isFinite()) {
            textSizeSp.coerceIn(SafeChatOverlayService.MIN_TEXT_SIZE_SP, SafeChatOverlayService.MAX_TEXT_SIZE_SP)
        } else {
            SafeChatOverlayService.DEFAULT_TEXT_SIZE_SP
        }

        val intent = Intent(this, SafeChatOverlayService::class.java).apply {
            putExtra(SafeChatOverlayService.EXTRA_PLATFORM, platform)
            putExtra(SafeChatOverlayService.EXTRA_TARGET_ID, targetId)
            putExtra(SafeChatOverlayService.EXTRA_TEXT_SIZE_SP, safeSize)
            putExtra(SafeChatOverlayService.EXTRA_PORT_W, portProf.w.coerceIn(0.25f, 0.95f))
            putExtra(SafeChatOverlayService.EXTRA_PORT_H, portProf.h.coerceIn(0.15f, 0.75f))
            putExtra(SafeChatOverlayService.EXTRA_PORT_X, portProf.x.coerceIn(0f, 1f))
            putExtra(SafeChatOverlayService.EXTRA_PORT_Y, portProf.y.coerceIn(0f, 1f))
            putExtra(SafeChatOverlayService.EXTRA_LAND_W, landProf.w.coerceIn(0.25f, 0.95f))
            putExtra(SafeChatOverlayService.EXTRA_LAND_H, landProf.h.coerceIn(0.15f, 0.75f))
            putExtra(SafeChatOverlayService.EXTRA_LAND_X, landProf.x.coerceIn(0f, 1f))
            putExtra(SafeChatOverlayService.EXTRA_LAND_Y, landProf.y.coerceIn(0f, 1f))
            putExtra(SafeChatOverlayService.EXTRA_IS_TEST, isTest)
            if (isTest) {
                putExtra(SafeChatOverlayService.EXTRA_TEST_LANDSCAPE, testLandscape)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            if (!isTest) {
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        moveTaskToBack(true)
                    }
                }, 350L)
            }
        } catch (_: Exception) {
        }
    }
}
@Composable
fun SafeChatMainScreen(
    onSendOverlayCommand: (String, String, Boolean, Float, OverlayProfile, OverlayProfile, Boolean, Boolean) -> Unit,
    onRequestPermissions: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var allPermissionsGranted by remember { mutableStateOf(false) }

    var selectedTab by remember { mutableIntStateOf(0) }
    var urlInput by remember { mutableStateOf("") }
    var vpnKillSwitch by remember { mutableStateOf(MainActivity.sessionVpnKillSwitch) }
    var textSizeSp by remember { mutableFloatStateOf(MainActivity.sessionTextSizeSp) }

    var portProfile by remember { mutableStateOf(MainActivity.sessionPortProfile) }
    var landProfile by remember { mutableStateOf(MainActivity.sessionLandProfile) }
    var testOrientationTab by remember { mutableIntStateOf(0) }
    var isTestActive by remember { mutableStateOf(false) }

    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isLaunching by remember { mutableStateOf(false) }

    val activeProfile = if (testOrientationTab == 0) portProfile else landProfile

    LaunchedEffect(isLaunching) {
        if (isLaunching) {
            kotlinx.coroutines.delay(800L)
            isLaunching = false
        }
    }

    LaunchedEffect(textSizeSp, portProfile, landProfile, testOrientationTab, isTestActive) {
        MainActivity.sessionTextSizeSp = textSizeSp
        MainActivity.sessionPortProfile = portProfile
        MainActivity.sessionLandProfile = landProfile
        if (isTestActive) {
            kotlinx.coroutines.delay(45L)
            onSendOverlayCommand("TEST", "test", vpnKillSwitch, textSizeSp, portProfile, landProfile, true, testOrientationTab == 1)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val hasOverlay = Settings.canDrawOverlays(context)
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val hasBattery = pm.isIgnoringBatteryOptimizations(context.packageName)
                allPermissionsGranted = hasOverlay && hasBattery
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Safe Stream Chat (Read-Only)", style = MaterialTheme.typography.headlineSmall)

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { selectedTab = 0; urlInput = ""; errorMessage = null },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selectedTab == 0) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant
                )
            ) { Text("Twitch Чат") }

            Button(
                onClick = { selectedTab = 1; urlInput = ""; errorMessage = null },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selectedTab == 1) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant
                )
            ) { Text("YouTube Чат") }
        }
        OutlinedTextField(
            value = urlInput,
            onValueChange = { pasted ->
                urlInput = pasted.take(1000).replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
                errorMessage = null
            },
            label = {
                Text(
                    if (selectedTab == 0) "Ссылка https://twitch.tv..."
                    else "Ссылка https://youtube.com... или youtu.be/..."
                )
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done
            ),
            modifier = Modifier.fillMaxWidth()
        )

        if (errorMessage != null) {
            Text(text = errorMessage!!, color = MaterialTheme.colorScheme.error)
        }

        Text("Шрифт: ${textSizeSp.toInt()} sp", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = textSizeSp,
            onValueChange = { textSizeSp = round(it).coerceIn(10f, 24f) },
            valueRange = 10f..24f,
            steps = 13
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    testOrientationTab = 0
                    isTestActive = true
                    onSendOverlayCommand("TEST", "test", vpnKillSwitch, textSizeSp, portProfile, landProfile, true, false)
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (isTestActive && testOrientationTab == 0) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surface
                )
            ) { Text("Тест: Вертикально") }

            OutlinedButton(
                onClick = {
                    testOrientationTab = 1
                    isTestActive = true
                    onSendOverlayCommand("TEST", "test", vpnKillSwitch, textSizeSp, portProfile, landProfile, true, true)
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (isTestActive && testOrientationTab == 1) MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.surface
                )
            ) { Text("Тест: Горизонтально") }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Ширина: ${(activeProfile.w * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = activeProfile.w,
                    onValueChange = { v ->
                        if (testOrientationTab == 0) portProfile = portProfile.copy(w = v)
                        else landProfile = landProfile.copy(w = v)
                    },
                    valueRange = 0.25f..0.95f
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Высота: ${(activeProfile.h * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = activeProfile.h,
                    onValueChange = { v ->
                        if (testOrientationTab == 0) portProfile = portProfile.copy(h = v)
                        else landProfile = landProfile.copy(h = v)
                    },
                    valueRange = 0.15f..0.75f
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Позиция X: ${(activeProfile.x * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = activeProfile.x,
                    onValueChange = { v ->
                        if (testOrientationTab == 0) portProfile = portProfile.copy(x = v)
                        else landProfile = landProfile.copy(x = v)
                    },
                    valueRange = 0f..1f
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Позиция Y: ${(activeProfile.y * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = activeProfile.y,
                    onValueChange = { v ->
                        if (testOrientationTab == 0) portProfile = portProfile.copy(y = v)
                        else landProfile = landProfile.copy(y = v)
                    },
                    valueRange = 0f..1f
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("VPN Kill-Switch (пауза без VPN)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Switch(checked = vpnKillSwitch, onCheckedChange = { vpnKillSwitch = it; MainActivity.sessionVpnKillSwitch = it })
        }

        Button(
            enabled = !isLaunching,
            onClick = {
                if (selectedTab == 0) {
                    val channel = SecurityGuards.parseTwitchUrl(urlInput)
                    if (channel != null) {
                        isTestActive = false
                        isLaunching = true
                        urlInput = ""
                        onSendOverlayCommand("TWITCH", channel, vpnKillSwitch, textSizeSp, portProfile, landProfile, false, false)
                    } else {
                        errorMessage = "Ошибка: разрешены только ссылки https://twitch.tv"
                    }
                } else {
                    val videoId = SecurityGuards.parseYoutubeUrl(urlInput)
                    if (videoId != null) {
                        isTestActive = false
                        isLaunching = true
                        urlInput = ""
                        onSendOverlayCommand("YOUTUBE", videoId, vpnKillSwitch, textSizeSp, portProfile, landProfile, false, false)
                    } else {
                        errorMessage = "Ошибка: разрешены только ссылки YouTube трансляций"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Запустить безопасный оверлей") }

        OutlinedButton(
            onClick = onRequestPermissions,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (allPermissionsGranted) "Все права выданы ✓ (Оверлей и Фон)"
                else "Выдать права (Оверлей и Работа в фоне)"
            )
        }
    }
}