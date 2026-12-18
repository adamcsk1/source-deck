package com.adamcsk1.sourcedeck.ui

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.painterResource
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
    val device = state.inputs.find { it.id == focusedId }?.let(state::icon)
    val panelFocused = focusedId == SCREEN_TILE
    val accent by animateColorAsState(if (panelFocused) Twilight else device?.accent ?: Mint, tween(360), label = "ambient color")
    val first = state.visible.firstOrNull { it.id != state.active } ?: state.visible.firstOrNull()
    Column(
        Modifier.fillMaxSize().drawBehind {
            drawRect(
                Brush.radialGradient(
                    listOf(accent.copy(alpha = 0.2f), Color.Transparent),
                    center = Offset(size.width * 0.24f, 0f), radius = size.width * 0.72f,
                ),
            )
        }.padding(horizontal = 36.dp, vertical = 22.dp),
    ) {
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
            Action("Settings", Modifier.initialFocus(first == null), onClick = openSettings)
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 14.dp),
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
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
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
                    panelFocused -> "Turn off screen · Press OK again to wake"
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
        color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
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
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier.aspectRatio(1.95f).zIndex(progress).scale(1f + 0.07f * progress)
            .shadow((18 * progress).dp, shape, ambientColor = accent, spotColor = accent)
            .alpha(if (offline && !focused) 0.65f else 1f)
            .clip(shape).drawBehind {
                drawRect(
                    Brush.linearGradient(
                        listOf(lerp(Panel, accent, 0.22f), lerp(Panel, accent, 0.72f + 0.15f * progress)),
                        start = Offset(0f, size.height), end = Offset(size.width, 0f),
                    ),
                )
                val origin = Offset(size.width * 0.88f, size.height * 0.2f)
                drawCircle(Color.White.copy(alpha = 0.04f), size.width * 0.41f, origin)
                drawCircle(Color.White.copy(alpha = 0.07f), size.width * 0.49f, origin, style = Stroke(1.dp.toPx()))
            }
            .border((1 + 1.5f * progress).dp, Color.White.copy(alpha = 0.14f + 0.86f * progress), shape)
            .initialFocus(autoFocus)
            .pressable({ focused = it; if (it) onFocus() }, onClick)
            .padding(horizontal = 17.dp, vertical = 13.dp),
    ) {
        Text(
            if (title.equals(caption, true)) "EXTERNAL" else caption,
            color = Color.White.copy(alpha = 0.84f), fontSize = 12.sp, letterSpacing = 1.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (active || offline) {
            Row(
                Modifier.align(Alignment.TopEnd).background(Ink.copy(alpha = 0.55f), CircleShape)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.size(6.dp).background(if (active) Mint else Mist, CircleShape))
                Text(if (active) "Active" else "Disconnected", color = Color.White, fontSize = 11.sp)
            }
        }
        val wide = art == R.drawable.ic_amazonfiretv || art == R.drawable.ic_appletv
        Image(
            painterResource(art), contentDescription = null,
            modifier = Modifier.align(Alignment.Center).offset(y = (-4).dp).size(if (wide) 80.dp else 51.dp),
        )
        Text(
            title, modifier = Modifier.align(Alignment.BottomStart), color = Color.White,
            fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
