package com.androidcomfy.server

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private val permissionState = MutableStateFlow(
        PermissionState(
            hasStorageAccess = false,
            hasNotificationPermission = false,
        ),
    )

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServerRuntime.ensureInitialized(this)
        refreshPermissions()

        setContent {
            val snap by ServerRuntime.queue.snapshot.collectAsState()
            LaunchedEffect(snap.isBusy) {
                if (snap.isBusy) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            DisposableEffect(Unit) {
                onDispose {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            AndroidComfyTheme {
                DashboardScreen(
                    snapshotFlow = ServerRuntime.queue.snapshot,
                    configFlow = ServerRuntime.modelConfig,
                    vaeTilingFlow = ServerRuntime.defaultVaeTiling,
                    portFlow = ServerRuntime.serverPort,
                    permissionFlow = permissionState,
                    onStartServer = { port -> RenderServerService.start(this, port) },
                    onStopServer = { RenderServerService.stop(this) },
                    onRequestStoragePermission = { openAllFilesAccessSettings() },
                    onRequestNotificationPermission = { requestNotificationsPermission() },
                    onPreloadModels = { cfg -> runCatching { ServerRuntime.engine.ensureLoaded(cfg) } },
                    onCancelJob = { ServerRuntime.queue.cancel(null) },
                    onUnloadModels = { ServerRuntime.queue.unloadModels() },
                    onUpdateSettings = { settings -> ServerRuntime.updateSettings(settings) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        val storageGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        permissionState.value = PermissionState(
            hasStorageAccess = storageGranted,
            hasNotificationPermission = notifGranted,
        )
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(appIntent) }.onFailure {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    private fun requestNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
