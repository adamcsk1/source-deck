package com.adamcsk1.sourcedeck.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.adamcsk1.sourcedeck.R
import com.adamcsk1.sourcedeck.control.Device

val Ink = Color(0xFF080F1D)
val Panel = Color(0xFF152338)
val Mist = Color(0xFFB4C3D9)
val Mint = Color(0xFF62EAD0)
val Warning = Color(0xFFFFB69B)
val Twilight = Color(0xFF6950BD)

val Device.art get() = when (this) {
    Device.PLAYSTATION -> R.drawable.ic_playstation
    Device.XBOX -> R.drawable.ic_xbox
    Device.SWITCH -> R.drawable.ic_nintendoswitch
    Device.BLU_RAY -> R.drawable.ic_bluray
    Device.DVD -> R.drawable.ic_disc
    Device.FIRE_TV -> R.drawable.ic_amazonfiretv
    Device.APPLE_TV -> R.drawable.ic_appletv
    Device.CAST -> R.drawable.ic_chromecast
    Device.PC -> R.drawable.ic_pc
    Device.LAPTOP -> R.drawable.ic_laptop
    Device.AUDIO -> R.drawable.ic_receiver
    Device.CABLE -> R.drawable.ic_cable
    Device.HDMI -> R.drawable.ic_hdmi
    Device.AV -> R.drawable.ic_av
    Device.INPUT -> R.drawable.ic_input
}

val Device.accent get() = when (this) {
    Device.PLAYSTATION -> Color(0xFF256CF7)
    Device.XBOX -> Color(0xFF19A655)
    Device.SWITCH -> Color(0xFFF13F59)
    Device.BLU_RAY -> Color(0xFF109BC8)
    Device.DVD -> Color(0xFF7E92BC)
    Device.FIRE_TV -> Color(0xFFFF8031)
    Device.APPLE_TV -> Color(0xFF7F839C)
    Device.CAST -> Color(0xFF3B95FE)
    Device.PC -> Color(0xFF5065DD)
    Device.LAPTOP -> Color(0xFF975CEE)
    Device.AUDIO -> Color(0xFFE2A13B)
    Device.CABLE -> Color(0xFF0DA9A4)
    Device.AV -> Color(0xFFBD5898)
    Device.HDMI, Device.INPUT -> Color(0xFF587BAD)
}

@Composable
fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Image(painterResource(R.drawable.ic_launcher), null, Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)))
        Text(stringResource(R.string.app_name), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun Heading(text: String) {
    Text(text, color = Color.White, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun Caption(text: String, color: Color = Mist) {
    Text(text, color = color, fontSize = 15.sp, lineHeight = 21.sp)
}

@Composable
fun Modifier.initialFocus(enabled: Boolean = true): Modifier {
    if (!enabled) return this
    val requester = remember { FocusRequester() }
    LaunchedEffect(requester) { requester.requestFocus() }
    return focusRequester(requester)
}

@Composable
fun Modifier.pressable(onFocus: (Boolean) -> Unit, onClick: () -> Unit): Modifier =
    onFocusChanged { onFocus(it.isFocused) }
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            role = Role.Button,
            onClick = onClick,
        )

@Composable
fun Action(
    text: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.035f else 1f, tween(140), label = "button focus")
    val background by animateColorAsState(
        when {
            focused -> Color.White
            primary -> Mint
            else -> Color.White.copy(alpha = 0.09f)
        },
        tween(130), label = "button surface",
    )
    val ink = if (focused || primary) Ink else Color.White
    val shape = RoundedCornerShape(13.dp)
    Row(
        modifier.scale(scale).heightIn(min = 45.dp).clip(shape).background(background)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .pressable({ focused = it }, onClick).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (value == null) Arrangement.Center else Arrangement.SpaceBetween,
    ) {
        Text(text, color = ink, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        if (value != null) {
            Spacer(Modifier.width(10.dp))
            Text(value, color = if (focused) Ink else Mist, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
