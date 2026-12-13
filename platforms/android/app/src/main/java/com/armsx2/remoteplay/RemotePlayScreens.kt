SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

package com.armsx2.remoteplay

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.ui.common.ArmsBackdrop
import com.armsx2.ui.common.ArmsTopBar
import com.armsx2.ui.common.GlassPanel
import com.armsx2.ui.common.RoundAction
import com.armsx2.ui.settings.SegmentedRow
import com.armsx2.ui.settings.ToggleRow
import com.armsx2.ui.settings.controllerFocusable
import kotlinx.coroutines.delay
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface

/**
 * Remote play from the library: join a friend as player 2, on the same Wi-Fi or with the invite
 * code they sent. Hosting is in the in-game menu (Friends), since only a running game can be hosted.
 */@Composable
fun RemotePlayHostPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val status by RemotePlayHost.status
    val players by RemotePlayHost.players
    val preset by RemotePlayHost.multitapPreset
    val wifiAddress by RemotePlayHost.wifiAddress
    val localNetwork = rememberLocalNetworkAccess()
    val hostWifi = {
        localNetwork { allowed ->
            if (allowed) RemotePlayHost.startWifi(context) else RemotePlayHost.refuseLocalNetwork()
        }
    }
    val invite = { localNetwork { RemotePlayHost.createInvite(context) } }
    val stop = { RemotePlayHost.stop() }

    GlassPanel(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("${str("remoteplay.title")} (4P Multitap)")

            val presets = RemotePlayHost.MultitapPreset.entries
            SegmentedRow(
                label = "Controller Slots",
                options = listOf("SmackDown 4P (1-B..D)", "Port 2 + Tap (2-A..1-C)"),
                selectedIndex = presets.indexOf(preset),
                description = "Tap a connected player's Slot button anytime to swap ports.",
            ) { index ->
                RemotePlayHost.setMultitapPreset(presets[index])
            }

            if (players.isNotEmpty()) {
                Text(
                    "Players (${players.size + 1}/4): P1 Host (1-A)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                players.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val stateText = when {
                            p.playing -> "Playing"
                            p.asking -> "Waiting approval"
                            else -> "Connecting"
                        }
                        Text(
                            "${RemotePlayHost.slotLabel(p.slot)}: ${p.name} ($stateText)",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { RemotePlayHost.cyclePlayerSlot(p.id) },
                                modifier = Modifier.controllerFocusable("rp.slot.${p.id}") { RemotePlayHost.cyclePlayerSlot(p.id) },
                            ) { Text("Slot") }
                            OutlinedButton(
                                onClick = { RemotePlayHost.kickPlayer(p.id) },
                                modifier = Modifier.controllerFocusable("rp.kick.${p.id}") { RemotePlayHost.kickPlayer(p.id) },
                            ) { Text("Kick") }
                        }
                    }
                }
            }

            when (val current = status) {
                RemotePlayHost.Status.Off -> {
                    Text(
                        str("remoteplay.host.explain"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = hostWifi,
                            modifier = Modifier.controllerFocusable("remoteplay.host.wifi", onConfirm = hostWifi),
                        ) { Text(str("remoteplay.host.wifi")) }
                        Button(
                            onClick = invite,
                            modifier = Modifier.controllerFocusable("remoteplay.host.invite", onConfirm = invite),
                        ) { Text(str("remoteplay.host.invite")) }
                    }
                }

                is RemotePlayHost.Status.Waiting -> {
                    Busy(str("remoteplay.host.waiting"))
                    current.address?.let {
                        Text(
                            str("remoteplay.host.address").format(it),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = invite,
                            modifier = Modifier.controllerFocusable("remoteplay.host.invite", onConfirm = invite),
                        ) { Text(str("remoteplay.host.invite")) }
                        StopButton(stop)
                    }
                }

                is RemotePlayHost.Status.Inviting -> {
                    val lobbyCode = current.lobbyCode
                    if (lobbyCode != null) LobbyInvitePanel(lobbyCode, stop) else InvitePanel(current.code, stop)
                }

                is RemotePlayHost.Status.Connecting -> {
                    Busy(str("remoteplay.host.connecting").format(current.viewer))
                    StopButton(stop)
                }

                is RemotePlayHost.Status.Asking -> AskPanel(current.viewer)

                is RemotePlayHost.Status.Playing -> {
                    if (players.size < 3) {
                        wifiAddress?.let {
                            Text(
                                "More friends can join on Wi-Fi: $it",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (wifiAddress == null) {
                                Button(
                                    onClick = hostWifi,
                                    modifier = Modifier.controllerFocusable("remoteplay.host.wifi", onConfirm = hostWifi),
                                ) { Text("Open Wi-Fi") }
                            }
                            Button(
                                onClick = invite,
                                modifier = Modifier.controllerFocusable("remoteplay.host.invite", onConfirm = invite),
                            ) { Text("Add Friend (${players.size + 1}/4)") }
                            StopButton(stop)
                        }
                    } else {
                        Text("4/4 Players Connected!", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        StopButton(stop)
                    }
                }

                is RemotePlayHost.Status.Failed -> {
                    ErrorText(current.message)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = hostWifi,
                            modifier = Modifier.controllerFocusable("remoteplay.host.wifi", onConfirm = hostWifi),
                        ) { Text(str("remoteplay.host.wifi")) }
                        Button(
                            onClick = invite,
                            modifier = Modifier.controllerFocusable("remoteplay.host.invite", onConfirm = invite),
                        ) { Text(str("remoteplay.host.invite")) }
                    }
                }
            }
        }
    }
}
