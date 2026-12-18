package com.adamcsk1.sourcedeck

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.MaterialTheme
import com.adamcsk1.sourcedeck.control.Deck
import com.adamcsk1.sourcedeck.data.LocalProfile
import com.adamcsk1.sourcedeck.network.WebOsSocket
import com.adamcsk1.sourcedeck.ui.SourceDeck

class DeckModel(application: Application) : AndroidViewModel(application) {
    val deck = Deck(viewModelScope, LocalProfile(application)) { address, pin, key ->
        WebOsSocket(address, pin, key)
    }
}

class MainActivity : ComponentActivity() {
    private val model by viewModels<DeckModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme { SourceDeck(model.deck) }
        }
    }
}
