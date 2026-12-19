package com.adamcsk1.sourcedeck

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.MaterialTheme
import com.adamcsk1.sourcedeck.control.Deck
import com.adamcsk1.sourcedeck.control.SavedRecovery
import com.adamcsk1.sourcedeck.data.LocalProfile
import com.adamcsk1.sourcedeck.network.WebOsSocket
import com.adamcsk1.sourcedeck.ui.NetworkAccess
import com.adamcsk1.sourcedeck.ui.SourceDeck
import java.io.IOException

private const val RECOVERY = "sourcedeck.recovery"

private fun Context.canReachTv() = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

class DeckModel(application: Application, state: SavedStateHandle) : AndroidViewModel(application) {
    private val recovery = state.getMutableStateFlow<SavedRecovery?>(RECOVERY, null)
    val deck = Deck(viewModelScope, LocalProfile(application), SystemClock::elapsedRealtime, recovery) { address, pin, key ->
        if (!application.canReachTv()) throw IOException("Local network access is required")
        WebOsSocket(address, pin, key)
    }
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<DeckModel>()
    private var allowed by mutableStateOf(false)
    private var denied by mutableStateOf(false)
    private val requestAccess = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        allowed = granted
        denied = !granted
    }

    override fun onResume() {
        super.onResume()
        allowed = canReachTv()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Launcher extras otherwise become default SavedStateHandle values.
        intent.removeExtra(RECOVERY)
        super.onCreate(savedInstanceState)
        allowed = canReachTv()
        setContent {
            MaterialTheme {
                // Constructing the model immediately reconnects to a saved TV.
                if (allowed) SourceDeck(model.deck)
                else NetworkAccess(
                    denied,
                    request = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
                            requestAccess.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        }
                    },
                    settings = {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                    },
                )
            }
        }
    }
}
