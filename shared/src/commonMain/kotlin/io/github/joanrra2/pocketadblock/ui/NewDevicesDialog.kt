package io.github.joanrra2.pocketadblock.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.joanrra2.pocketadblock.board.BoardClient

/**
 * Devices the board never saw before (GET /api/newdevices, firmware 0.8): how many it
 * knows, whether it is still learning, and the new ones since it last started.
 */
@Composable
fun NewDevicesDialog(
    title: String,
    strings: Strings,
    load: suspend () -> BoardClient.NewDevices?,
    onDismiss: () -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var devices by remember { mutableStateOf<BoardClient.NewDevices?>(null) }
    LaunchedEffect(Unit) {
        devices = load()
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tokens.s1,
        title = { Text(title, fontSize = 17.sp) },
        text = {
            val d = devices
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).testTag("new-devices"),
            ) {
                when {
                    loading -> Text(strings.checking, color = Tokens.muted, fontSize = 13.sp)
                    d == null -> Text(strings.newDevicesUnavailable, color = Tokens.muted, fontSize = 13.sp)
                    else -> {
                        Text(newDevicesState(d, strings), color = Tokens.muted, fontSize = 12.sp)
                        if (d.recent.isEmpty()) Text(strings.newDevicesNone, color = Tokens.text, fontSize = 14.sp)
                        d.recent.forEach { x ->
                            Column {
                                Text(x.ip, color = Tokens.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text(
                                    "${x.mac} · ${strings.newDeviceAgo.fill(formatDuration(x.ago))}",
                                    color = Tokens.muted,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                        Text(strings.newDevicesNote, color = Tokens.muted, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
}

/** "Learning the devices at home: 12 so far, 2 d left." or "Knows 14 devices." */
internal fun newDevicesState(d: BoardClient.NewDevices, strings: Strings): String =
    if (d.learning) strings.newDevicesLearning.fill(d.known, formatDuration(d.learnLeft))
    else strings.newDevicesKnown.fill(d.known)

/** The card's line about new devices in the last 24 h, or null when there are none. */
internal fun newDevicesLine(d: BoardClient.NewDevices?, strings: Strings): String? {
    val today = d?.today ?: return null
    return when (today.size) {
        0 -> null
        1 -> strings.newDeviceLine.fill(today[0].ip, formatDuration(today[0].ago))
        else -> strings.newDevicesLine.fill(today.size)
    }
}

/** The card's Internet line and whether it is bad news, or null before the first answer. */
internal fun internetLine(i: BoardClient.Internet?, strings: Strings): Pair<String, Boolean>? {
    if (i == null || !i.known) return null
    return if (i.online) strings.internetOk.fill(i.latency) to false
    else strings.internetDown.fill(formatDuration(i.downFor)) to true
}
