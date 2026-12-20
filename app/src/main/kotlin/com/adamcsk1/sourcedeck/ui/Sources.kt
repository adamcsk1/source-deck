package com.adamcsk1.sourcedeck.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.tv.material3.Text
import com.adamcsk1.sourcedeck.R
import com.adamcsk1.sourcedeck.control.*

private const val SCREEN_TILE = "action:screen-off"

@Composable
fun Sources(state: DeckState, openSettings: () -> Unit, select: (String) -> Unit, screenOff: () -> Unit) {
    var focusedId by remember { mutableStateOf<String?>(null) }
    var settingsFocused by remember { mutableStateOf(false) }
    val first = state.visible.firstOrNull { it.id != state.active } ?: state.visible.firstOrNull()
    Column(Modifier.fillMaxSize().padding(horizontal = 36.dp, vertical = 22.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Brand()
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(7.dp).background(Mint, CircleShape))
            Spacer(Modifier.width(8.dp))
            Caption("LG webOS  ·  ${state.profile.address}")
            Spacer(Modifier.width(18.dp))
            Action(
                "Settings", Modifier.initialFocus(first == null).onFocusChanged { settingsFocused = it.isFocused },
                onClick = openSettings,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Heading("TV inputs")
            Caption("${state.visible.size} ${if (state.visible.size == 1) "source" else "sources"}")
        }
        if (first == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Caption("No inputs visible. Refresh sources or show disconnected inputs in Settings.")
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                items(state.visible, key = { it.id }) { input ->
                    val icon = state.icon(input)
                    DeckCard(
                        input.port, state.title(input), icon.art, icon.accent,
                        active = state.active == input.id,
                        offline = input.connected == false && state.active != input.id,
                        autoFocus = input == first && focusedId == null,
                        onFocus = { focusedId = input.id },
                        onClick = { select(input.id) },
                    )
                }
                item(key = SCREEN_TILE) {
                    DeckCard(
                        "DISPLAY", "Screen Off", R.drawable.ic_screen_off, Twilight,
                        onFocus = { focusedId = SCREEN_TILE }, onClick = screenOff,
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.problem != null) {
                Caption(state.problem.message(), Warning)
            } else if (state.storageFailure == StorageFailure.SAVE) {
                Caption("Changes not saved. Open Settings to retry.", Warning)
            } else {
                val action = when {
                    settingsFocused -> "Open settings"
                    focusedId == SCREEN_TILE -> "Turn off screen · Press OK again to wake"
                    focusedId == state.active && state.active != null -> "Current input"
                    else -> "Switch input"
                }
                KeyHint("OK", action)
                Spacer(Modifier.width(10.dp))
                KeyHint("Back", "Exit")
            }
        }
    }
}

@Composable
private fun KeyHint(button: String, label: String) {
    Text(
        button, modifier = Modifier.border(1.dp, Mist.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        color = Chalk, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
    )
    Text(label, color = Mist, fontSize = 13.sp)
}

@Composable
private fun DeckCard(
    caption: String,
    title: String,
    art: Int,
    accent: Color,
    active: Boolean = false,
    offline: Boolean = false,
    autoFocus: Boolean = false,
    onFocus: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val progress by animateFloatAsState(if (focused) 1f else 0f, tween(180), label = "source focus")
    val radius = 12.dp
    val shape = RoundedCornerShape(radius)
    Box(
        Modifier.aspectRatio(1.95f).zIndex(progress).scale(1f + 0.035f * progress)
            .alpha(if (offline && !focused) 0.8f else 1f)
            .drawBehind {
                if (progress == 0f) return@drawBehind
                // Echo the two offset back cards in the SourceDeck mark.
                val step = 4.dp.toPx() * progress
                val offset = Offset(-step, -step)
                val corner = CornerRadius(radius.toPx())
                drawRoundRect(Color(0xFF575EB7), offset * 2f, size * 0.90f, corner)
                drawRoundRect(Color(0xFF3389BB), offset, size * 0.95f, corner)
            }
            .clip(shape).background(lerp(Panel, accent, 0.24f + 0.16f * progress))
            .border((1 + 1.5f * progress).dp, Chalk.copy(alpha = 0.12f + 0.88f * progress), shape)
            .initialFocus(autoFocus)
            .pressable({ focused = it; if (it) onFocus() }, onClick)
            .padding(horizontal = 17.dp, vertical = 13.dp),
    ) {
        val titleIsPort = title.equals(caption, ignoreCase = true)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val labelColor = Chalk.copy(alpha = 0.85f)
            Text(
                if (titleIsPort) "EXTERNAL" else caption, modifier = Modifier.weight(1f),
                color = labelColor, fontSize = 13.sp, letterSpacing = 1.sp,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            )
            if (active || offline) {
                val statusColor = if (active) Mint else labelColor
                Box(Modifier.size(6.dp).background(statusColor, CircleShape))
                Text(if (active) "Active" else "Disconnected", color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
        }
        val wide = art == R.drawable.ic_amazonfiretv || art == R.drawable.ic_appletv
        Image(
            painterResource(art), contentDescription = null, colorFilter = IconTint,
            modifier = Modifier.align(Alignment.Center).offset(y = (-4).dp).size(if (wide) 80.dp else 51.dp),
        )
        Text(
            title, modifier = Modifier.align(Alignment.BottomStart), color = Chalk,
            fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = if (titleIsPort) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
        )
    }
}
