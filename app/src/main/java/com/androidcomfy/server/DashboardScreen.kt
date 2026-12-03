package com.androidcomfy.server

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale

data class PermissionState(
    val hasStorageAccess: Boolean,
    val hasNotificationPermission: Boolean,
)

private val DarkPalette = darkColorScheme(
    primary = Color(0xFF7DD3FC),
    onPrimary = Color(0xFF082F49),
    secondary = Color(0xFFA7F3D0),
    background = Color(0xFF0B1120),
    surface = Color(0xFF111827),
    surfaceVariant = Color(0xFF1E293B),
    error = Color(0xFFFCA5A5),
)

@Composable
fun AndroidComfyTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkPalette, content = content)
}

@Composable
fun DashboardScreen(
    snapshotFlow: StateFlow<ServerSnapshot>,
    configFlow: StateFlow<SdModelConfig>,
    vaeTilingFlow: StateFlow<Boolean>,
    portFlow: StateFlow<Int>,
    permissionFlow: StateFlow<PermissionState>,
    onStartServer: (Int) -> Unit,
    onStopServer: () -> Unit,
    onRequestStoragePermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onPreloadModels: suspend (SdModelConfig) -> Result<String>,
    onCancelJob: () -> Unit,
    onUnloadModels: () -> Unit,
    onUpdateSettings: (DashboardSettings) -> Unit,
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val snap by snapshotFlow.collectAsState()
    val modelConfig by configFlow.collectAsState()
    val defaultVaeTiling by vaeTilingFlow.collectAsState()
    val port by portFlow.collectAsState()
    val permissions by permissionFlow.collectAsState()

    var endpoints by remember { mutableStateOf(discoverServerEndpoints(port)) }
    var telemetry by remember { mutableStateOf(ServerRuntime.telemetryProvider.snapshot()) }
    var devices by remember { mutableStateOf<List<ComputeDevice>>(emptyList()) }
    var sdVersion by remember { mutableStateOf("loading...") }
    var copiedMessage by remember { mutableStateOf<String?>(null) }
    var preloadBusy by remember { mutableStateOf(false) }
    var preloadMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            devices = ServerRuntime.engine.listDevices()
            sdVersion = runCatching { SdNativeBridge.nativeVersion() }.getOrElse { "unavailable" }
        }
    }

    LaunchedEffect(port) {
        while (true) {
            telemetry = ServerRuntime.telemetryProvider.snapshot()
            endpoints = discoverServerEndpoints(port)
            delay(2000L)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ServerControlCard(
                snap = snap,
                port = port,
                endpoints = endpoints,
                copiedMessage = copiedMessage,
                onToggleServer = {
                    if (snap.serverRunning) onStopServer() else onStartServer(port)
                },
                onCopyUrl = { url ->
                    copyToClipboard(context, url)
                    copiedMessage = "Copied $url"
                },
                onRefreshEndpoints = {
                    endpoints = discoverServerEndpoints(port)
                    copiedMessage = null
                },
            )

            PermissionsCard(
                permissions = permissions,
                onRequestStoragePermission = onRequestStoragePermission,
                onRequestNotificationPermission = onRequestNotificationPermission,
            )

            RenderStatusCard(
                snap = snap,
                preloadBusy = preloadBusy,
                preloadMessage = preloadMessage,
                onPreload = {
                    preloadBusy = true
                    preloadMessage = null
                    uiScope.launch {
                        val result = withContext(Dispatchers.IO) { onPreloadModels(modelConfig) }
                        preloadMessage = result.fold(
                            onSuccess = { backend -> "Loaded on $backend" },
                            onFailure = { err -> "Load failed: ${err.message}" },
                        )
                        preloadBusy = false
                    }
                },
                onCancel = onCancelJob,
                onUnload = onUnloadModels,
            )

            TelemetryCard(telemetry = telemetry)

            ModelConfigCard(
                config = modelConfig,
                defaultVaeTiling = defaultVaeTiling,
                devices = devices,
                sdVersion = sdVersion,
                onUpdateConfig = { updatedConfig, updatedTiling ->
                    onUpdateSettings(
                        DashboardSettings(
                            modelConfig = updatedConfig,
                            defaultVaeTiling = updatedTiling,
                            port = port,
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun ServerControlCard(
    snap: ServerSnapshot,
    port: Int,
    endpoints: List<NetworkEndpoint>,
    copiedMessage: String?,
    onToggleServer: () -> Unit,
    onCopyUrl: (String) -> Unit,
    onRefreshEndpoints: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("AndroidComfy", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        "Anima 1.1 Vulkan Server",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusBadge(
                    text = if (snap.serverRunning) "RUNNING :$port" else "STOPPED",
                    ok = snap.serverRunning,
                )
            }

            Button(
                onClick = onToggleServer,
                modifier = Modifier.fillMaxWidth(),
                colors = if (snap.serverRunning) {
                    ButtonDefaults.buttonColors(containerColor = Color(0xFF991B1B), contentColor = Color.White)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(if (snap.serverRunning) "Stop Server" else "Start Server")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Endpoints (tap to copy)", style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onRefreshEndpoints) { Text("Refresh") }
            }

            if (endpoints.isEmpty()) {
                Text(
                    "No LAN/Tailscale IPv4 interfaces detected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    endpoints.forEach { ep ->
                        AssistChip(
                            onClick = { onCopyUrl(ep.url) },
                            label = {
                                Text(
                                    "${ep.label}: ${ep.url}",
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
            }

            if (copiedMessage != null) {
                Text(copiedMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    permissions: PermissionState,
    onRequestStoragePermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Permissions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            PermissionRow(
                title = "All Files Access (/sdcard/AndroidComfy/models)",
                granted = permissions.hasStorageAccess,
                onGrant = onRequestStoragePermission,
            )
            PermissionRow(
                title = "Notifications (Foreground Service progress)",
                granted = permissions.hasNotificationPermission,
                onGrant = onRequestNotificationPermission,
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    onGrant: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        if (granted) {
            StatusBadge(text = "Granted", ok = true)
        } else {
            OutlinedButton(onClick = onGrant) {
                Text("Grant")
            }
        }
    }
}

@Composable
private fun RenderStatusCard(
    snap: ServerSnapshot,
    preloadBusy: Boolean,
    preloadMessage: String?,
    onPreload: () -> Unit,
    onCancel: () -> Unit,
    onUnload: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Render & Queue", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                StatusBadge(
                    text = if (snap.modelLoaded) (snap.activeBackend ?: "Loaded") else "Cold",
                    ok = snap.modelLoaded,
                )
            }

            if (snap.activeJobId != null) {
                val passLabel = if (snap.samplePass > 0) "Pass ${snap.samplePass}" else (snap.stage ?: "running")
                val stepLabel = if (snap.totalSteps > 0) "${snap.completedSteps}/${snap.totalSteps}" else "..."
                Text(
                    "Job ${snap.activeJobId} — $passLabel — Step $stepLabel (queued: ${snap.queueDepth})",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                if (snap.totalSteps > 0) {
                    val fraction = (snap.completedSteps.toFloat() / snap.totalSteps.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            } else {
                Text(
                    "Idle — queued jobs: ${snap.queueDepth}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!snap.lastError.isNullOrBlank()) {
                Text(
                    "Last error: ${snap.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (preloadMessage != null) {
                Text(preloadMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onPreload,
                    enabled = !preloadBusy && snap.activeJobId == null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (preloadBusy) "Loading..." else "Preload")
                }
                OutlinedButton(
                    onClick = onCancel,
                    enabled = snap.activeJobId != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Cancel")
                }
                OutlinedButton(
                    onClick = onUnload,
                    enabled = snap.modelLoaded && snap.activeJobId == null && !preloadBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Unload")
                }
            }
        }
    }
}

@Composable
private fun TelemetryCard(telemetry: SystemTelemetry) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Device Telemetry", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val thermalOk = telemetry.thermalStatus == "NONE" || telemetry.thermalStatus == "LIGHT"
                val headroomText = telemetry.thermalHeadroom?.let {
                    String.format(Locale.US, " (%.0f%%)", it * 100f)
                } ?: ""
                StatusBadge(text = "${telemetry.thermalStatus}$headroomText", ok = thermalOk)
            }

            val usedGb = telemetry.ramUsedMb / 1024f
            val totalGb = telemetry.ramTotalMb.coerceAtLeast(1L) / 1024f
            val availGb = telemetry.ramAvailableMb / 1024f
            val fraction = (telemetry.ramUsedMb.toFloat() / telemetry.ramTotalMb.coerceAtLeast(1L).toFloat())
                .coerceIn(0f, 1f)

            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    String.format(Locale.US, "RAM: %.2f / %.2f GB (%.2f GB free)", usedGb, totalGb, availGb),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                if (telemetry.lowMemory) {
                    Text("LOW MEM", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun ModelConfigCard(
    config: SdModelConfig,
    defaultVaeTiling: Boolean,
    devices: List<ComputeDevice>,
    sdVersion: String,
    onUpdateConfig: (SdModelConfig, Boolean) -> Unit,
) {
    var modelScanTick by remember { mutableStateOf(0) }
    val modelsDir = remember(config.diffusionModelPath) {
        File(config.diffusionModelPath).parent ?: "/sdcard/AndroidComfy/models"
    }
    val availableModels = remember(modelsDir, modelScanTick) {
        scanModelFiles(modelsDir)
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Model & Backend", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { modelScanTick++ }) {
                    Text("Refresh (${availableModels.size})")
                }
            }

            ModelDropdownField(
                label = "Diffusion Model (GGUF / Safetensors)",
                selectedPath = config.diffusionModelPath,
                availablePaths = availableModels,
                onSelectPath = { onUpdateConfig(config.copy(diffusionModelPath = it), defaultVaeTiling) },
            )
            ModelDropdownField(
                label = "Text Encoder (Qwen3-0.6B)",
                selectedPath = config.llmPath,
                availablePaths = availableModels,
                onSelectPath = { onUpdateConfig(config.copy(llmPath = it), defaultVaeTiling) },
            )
            ModelDropdownField(
                label = "VAE (Qwen-Image VAE)",
                selectedPath = config.vaePath,
                availablePaths = availableModels,
                onSelectPath = { onUpdateConfig(config.copy(vaePath = it), defaultVaeTiling) },
            )
            OutlinedTextField(
                value = config.loraModelDir,
                onValueChange = { onUpdateConfig(config.copy(loraModelDir = it), defaultVaeTiling) },
                label = { Text("LoRA Directory") },
                singleLine = true,
                supportingText = {
                    val dirExists = remember(config.loraModelDir) {
                        config.loraModelDir.isNotBlank() && File(config.loraModelDir).isDirectory
                    }
                    Text(
                        if (dirExists) "Directory found (use <lora:name:weight> in prompt)" else "Create folder for <lora:name:weight> tags",
                        color = if (dirExists) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Text Encoder on CPU", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Keeps Qwen3-0.6B off GPU memory (all=Vulkan,te=cpu)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = config.clipOnCpu,
                    onCheckedChange = { onUpdateConfig(config.copy(clipOnCpu = it), defaultVaeTiling) },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("VAE Tiling (<=1024px)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Auto-enabled >1024px or Hires Fix (512px tiles)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = defaultVaeTiling,
                    onCheckedChange = { onUpdateConfig(config, it) },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Flash Attention", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Off recommended for Mali-G925 Vulkan stability",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = config.flashAttn,
                    onCheckedChange = { onUpdateConfig(config.copy(flashAttn = it), defaultVaeTiling) },
                )
            }

            Text("Compute Backend", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = config.backendPreference == BackendPreference.VULKAN_AUTO && config.preferredDevice == null,
                    onClick = {
                        onUpdateConfig(
                            config.copy(backendPreference = BackendPreference.VULKAN_AUTO, preferredDevice = null),
                            defaultVaeTiling,
                        )
                    },
                    label = { Text("Auto (Vulkan)") },
                )
                devices.filter { it.name.startsWith("Vulkan", ignoreCase = true) }.forEach { dev ->
                    FilterChip(
                        selected = config.backendPreference == BackendPreference.VULKAN_AUTO &&
                            config.preferredDevice == dev.name,
                        onClick = {
                            onUpdateConfig(
                                config.copy(backendPreference = BackendPreference.VULKAN_AUTO, preferredDevice = dev.name),
                                defaultVaeTiling,
                            )
                        },
                        label = { Text(dev.name) },
                    )
                }
                FilterChip(
                    selected = config.backendPreference == BackendPreference.CPU_ONLY,
                    onClick = {
                        onUpdateConfig(
                            config.copy(backendPreference = BackendPreference.CPU_ONLY, preferredDevice = "cpu"),
                            defaultVaeTiling,
                        )
                    },
                    label = { Text("CPU Only") },
                )
            }

            Text("VAE Backend", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = config.vaeBackend.isNullOrBlank() || config.vaeBackend.equals("auto", ignoreCase = true),
                    onClick = { onUpdateConfig(config.copy(vaeBackend = null), defaultVaeTiling) },
                    label = { Text("Auto") },
                )
                FilterChip(
                    selected = config.vaeBackend.equals("cpu", ignoreCase = true),
                    onClick = { onUpdateConfig(config.copy(vaeBackend = "cpu"), defaultVaeTiling) },
                    label = { Text("CPU") },
                )
                devices.filter { it.name.startsWith("Vulkan", ignoreCase = true) }.forEach { dev ->
                    FilterChip(
                        selected = config.vaeBackend.equals(dev.name, ignoreCase = true),
                        onClick = { onUpdateConfig(config.copy(vaeBackend = dev.name), defaultVaeTiling) },
                        label = { Text(dev.name) },
                    )
                }
            }

            Text("Threads", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(3, 4, 6, 8).forEach { count ->
                    FilterChip(
                        selected = config.threads == count,
                        onClick = { onUpdateConfig(config.copy(threads = count), defaultVaeTiling) },
                        label = { Text("$count") },
                    )
                }
            }

            Text("Weight Type (wtype)", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("auto" to "Auto", "q8_0" to "q8_0", "q6_k" to "q6_k", "f16" to "f16").forEach { (key, label) ->
                    FilterChip(
                        selected = normalizeWeightType(config.weightType) == key,
                        onClick = { onUpdateConfig(config.copy(weightType = key), defaultVaeTiling) },
                        label = { Text(label) },
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
            Text(
                "sd.cpp: $sdVersion",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

private val MODEL_FILE_EXTENSIONS = setOf("gguf", "safetensors", "pt", "ckpt")

private fun scanModelFiles(directoryPath: String): List<String> {
    val dir = File(directoryPath)
    if (!dir.isDirectory) return emptyList()
    return dir.listFiles()
        ?.filter { it.isFile && it.extension.lowercase(Locale.US) in MODEL_FILE_EXTENSIONS }
        ?.sortedBy { it.name.lowercase(Locale.US) }
        ?.map { it.absolutePath }
        .orEmpty()
}

private fun formatFileSizeShort(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)
    else -> "${bytes / 1024L} KB"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelDropdownField(
    label: String,
    selectedPath: String,
    availablePaths: List<String>,
    onSelectPath: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val options = remember(selectedPath, availablePaths) {
        if (selectedPath.isNotBlank() && selectedPath !in availablePaths) {
            listOf(selectedPath) + availablePaths
        } else {
            availablePaths
        }
    }
    val fileStatus = remember(selectedPath) {
        if (selectedPath.isBlank()) {
            0
        } else {
            val file = File(selectedPath)
            if (!file.isFile) {
                0
            } else {
                val readable = runCatching { FileInputStream(file).use { it.read() >= 0 } }.getOrDefault(false)
                if (readable) 2 else 1
            }
        }
    }
    val displayName = remember(selectedPath) {
        if (selectedPath.isBlank()) "(none)" else File(selectedPath).name
    }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
    ) {
        OutlinedTextField(
            value = displayName,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            singleLine = true,
            supportingText = {
                val (msg, color) = when (fileStatus) {
                    2 -> "Readable (${formatFileSizeShort(File(selectedPath).length())})" to MaterialTheme.colorScheme.secondary
                    1 -> "Permission denied — force-stop & reopen app" to MaterialTheme.colorScheme.error
                    else -> "Missing at $selectedPath" to MaterialTheme.colorScheme.error
                }
                Text(msg, color = color)
            },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            if (options.isEmpty()) {
                DropdownMenuItem(
                    text = { Text("No model files found in /sdcard/AndroidComfy/models") },
                    onClick = { expanded = false },
                    enabled = false,
                )
            } else {
                options.forEach { path ->
                    val f = File(path)
                    val sizeSuffix = if (f.isFile) " (${formatFileSizeShort(f.length())})" else " (missing)"
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "${f.name}$sizeSuffix",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        onClick = {
                            onSelectPath(path)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, ok: Boolean) {
    val bg = if (ok) Color(0xFF064E3B) else Color(0xFF334155)
    val fg = if (ok) Color(0xFFA7F3D0) else Color(0xFFE2E8F0)
    Surface(color = bg, shape = MaterialTheme.shapes.small) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("AndroidComfy URL", text))
}
