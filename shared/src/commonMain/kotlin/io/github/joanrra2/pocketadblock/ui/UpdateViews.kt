package io.github.joanrra2.pocketadblock.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.joanrra2.pocketadblock.platform.Platform
import io.github.joanrra2.pocketadblock.update.AppRelease
import io.github.joanrra2.pocketadblock.update.AppUpdater
import io.github.joanrra2.pocketadblock.update.InstallResult
import io.github.joanrra2.pocketadblock.update.UpdateChecker
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** App updates on the home screen: an offer at the top, the on/off switch at the bottom. */
class AppUpdates(val updater: AppUpdater, val checker: UpdateChecker) {
    var offer by mutableStateOf<AppRelease?>(null)
    var enabled by mutableStateOf(checker.enabled)
    /** Download progress 0..100 (-1: size unknown), or null when not downloading. */
    var progress by mutableStateOf<Int?>(null)
    var message by mutableStateOf<String?>(null)
}

/** Null where the app can't update itself (iOS), so nothing is shown or checked there. */
@Composable
fun rememberAppUpdates(platform: Platform): AppUpdates? {
    val updates = remember {
        platform.updater?.let { u ->
            AppUpdates(u, UpdateChecker(platform.httpClient(), platform.settings, u.feedUrl) { Clock.System.now().toEpochMilliseconds() })
        }
    } ?: return null
    LaunchedEffect(updates.enabled) {
        updates.offer = updates.checker.check(updates.updater.currentVersion)
    }
    return updates
}

@Composable
fun UpdateBanner(updates: AppUpdates, strings: Strings, openInBrowser: (String) -> Unit) {
    val release = updates.offer ?: return
    val scope = rememberCoroutineScope()
    val busy = updates.progress != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .background(Tokens.s2, RoundedCornerShape(16.dp))
            .border(1.dp, Tokens.accent, RoundedCornerShape(16.dp))
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 6.dp)
            .testTag("app-update"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(strings.updateAvailable.fill(release.version), color = Tokens.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        updates.progress?.let { p ->
            Text(strings.updateDownloading.fill(if (p >= 0) "$p %" else ""), color = Tokens.muted, fontSize = 13.sp)
        }
        updates.message?.let { Text(it, color = Tokens.warn, fontSize = 13.sp, modifier = Modifier.testTag("app-update-message")) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { openInBrowser(release.pageUrl) }) { Text(strings.updateWhatsNew, color = Tokens.muted) }
            Box(Modifier.weight(1f))
            if (!busy) TextButton(onClick = { updates.offer = null; updates.message = null }) { Text(strings.updateLater, color = Tokens.muted) }
            Button(
                enabled = !busy,
                onClick = {
                    updates.message = null
                    updates.progress = -1
                    scope.launch {
                        val sha = updates.checker.sha256(release)
                        val result = if (sha == null) InstallResult.Failed("SHA256SUMS.txt")
                        else updates.updater.install(release, sha) { updates.progress = it }
                        updates.progress = null
                        updates.message = when (result) {
                            InstallResult.Started -> strings.updateConfirm
                            InstallResult.NeedsPermission -> strings.updateAllow
                            is InstallResult.Failed ->
                                if (result.reason == "checksum") strings.updateChecksum else strings.updateFailed.fill(result.reason)
                        }
                    }
                },
                modifier = Modifier.testTag("app-update-now"),
            ) { Text(strings.updateNow) }
        }
    }
}

/** The on/off switch for the daily check, with the app's version. */
@Composable
fun UpdateSwitch(updates: AppUpdates, strings: Strings) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(strings.updateCheck, color = Tokens.text, fontSize = 14.sp)
            Text(strings.updateCheckNote.fill(updates.updater.currentVersion ?: "dev"), color = Tokens.muted, fontSize = 12.sp)
        }
        Switch(
            checked = updates.enabled,
            onCheckedChange = { on ->
                updates.checker.enabled = on
                updates.enabled = on
                if (!on) updates.offer = null
            },
            modifier = Modifier.testTag("app-update-check"),
        )
    }
}
