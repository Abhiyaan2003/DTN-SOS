package dtnsos.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dtnsos.app.service.BleForegroundService
import dtnsos.app.ui.data.BleMeshUiRepository
import dtnsos.app.ui.data.LocalMeshUiRepository
import dtnsos.app.ui.haptics.AndroidHaptics
import dtnsos.app.ui.haptics.LocalHaptics
import dtnsos.app.ui.navigation.AppGate
import dtnsos.app.ui.theme.DtnTheme
import dtnsos.app.util.PermissionHelper
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var bleServiceState by mutableStateOf<BleForegroundService?>(null)
    private var isBound = false
    private var repositoryRef: BleMeshUiRepository? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? BleForegroundService.LocalBinder
            bleServiceState = binder?.getService()
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bleServiceState = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep screen on per PRD NFR-2 & AGENTS.md
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Ensure window background is solid black immediately
        window.decorView.setBackgroundColor(Color.parseColor("#050505"))
        enableEdgeToEdge()

        val serviceIntent = Intent(this, BleForegroundService::class.java)
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        val permLauncher = registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
        ) {
            repositoryRef?.refreshLocation()
            if (PermissionHelper.hasAllPermissions(this)) {
                val startIntent = Intent(this, BleForegroundService::class.java).apply {
                    action = BleForegroundService.ACTION_START
                }
                androidx.core.content.ContextCompat.startForegroundService(this, startIntent)
            }
        }

        if (!PermissionHelper.hasAllPermissions(this)) {
            permLauncher.launch(PermissionHelper.getRequiredPermissions())
        } else {
            val startIntent = Intent(this, BleForegroundService::class.java).apply {
                action = BleForegroundService.ACTION_START
            }
            androidx.core.content.ContextCompat.startForegroundService(this, startIntent)
        }

        setContent {
            val repository = remember {
                BleMeshUiRepository(
                    context = applicationContext,
                    getService = { bleServiceState }
                ).also { repositoryRef = it }
            }

            val boundService = bleServiceState

            // Sync with real service when available
            LaunchedEffect(boundService) {
                boundService?.let { service ->
                    service.uiState.collectLatest {
                        repository.syncFromService(service)
                    }
                }
            }

            val haptics = remember {
                AndroidHaptics(
                    context = applicationContext,
                    isEnabled = { repository.settings.value.haptics }
                )
            }

            CompositionLocalProvider(
                LocalMeshUiRepository provides repository,
                LocalHaptics provides haptics
            ) {
                DtnTheme {
                    AppGate()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
    }
}
