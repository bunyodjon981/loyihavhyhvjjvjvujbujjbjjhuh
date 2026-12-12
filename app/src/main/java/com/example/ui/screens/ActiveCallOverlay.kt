package com.example.ui.screens

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.call.WebRtcCallEngine
import com.example.model.ActiveCallState
import com.example.model.CallParticipant
import com.example.model.CallPhase
import com.example.model.CallType
import com.example.model.CountryOption
import com.example.model.ParticipantStatus
import com.example.model.PhoneNumberUtils
import com.example.model.UserProfile
import com.example.ui.theme.CallAcceptGreen
import com.example.ui.theme.CallEndRed
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.WarningAmber
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActiveCallOverlay(
    state: ActiveCallState,
    webRtcEngine: WebRtcCallEngine,
    registeredUsers: List<UserProfile>,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onEndCall: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onToggleCamera: () -> Unit,
    onSwitchCamera: () -> Unit,
    onAddParticipant: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val localVideoTrack by webRtcEngine.localVideoTrackFlow.collectAsStateWithLifecycle()
    val remoteVideoTracks by webRtcEngine.remoteVideoTracks.collectAsStateWithLifecycle()

    var showAddParticipantSheet by remember { mutableStateOf(false) }

    val isVideoActive = state.callType == CallType.VIDEO && state.phase != CallPhase.INCOMING
    val activeOrRingingRemotes = remember(state.participants, state.myPhone, state.peerPhone, state.peerName) {
        val list = state.participants.filter {
            it.phoneNumber != state.myPhone &&
                (it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING)
        }
        if (list.isEmpty() && state.peerPhone.isNotBlank()) {
            listOf(
                CallParticipant(
                    phoneNumber = state.peerPhone,
                    displayName = state.peerName.ifBlank {
                        PhoneNumberUtils.formatForDisplay(state.peerPhone)
                    },
                    status = ParticipantStatus.RINGING
                )
            )
        } else {
            list
        }
    }
    val canAddMore = state.phase != CallPhase.INCOMING &&
        state.phase != CallPhase.ENDED &&
        state.activeParticipantCount < PhoneNumberUtils.MAX_GROUP_PARTICIPANTS

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF062019),
                        Color(0xFF0A141A),
                        Color(0xFF05090C)
                    )
                )
            )
    ) {
        if (isVideoActive) {
            VideoCallStage(
                state = state,
                localVideoTrack = localVideoTrack,
                remoteVideoTracks = remoteVideoTracks,
                remoteParticipants = activeOrRingingRemotes,
                eglContext = webRtcEngine.eglBase.eglBaseContext
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Header
            if (isVideoActive) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color.Black.copy(alpha = 0.55f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val titleText = if (activeOrRingingRemotes.size > 1) {
                                "Guruh video (${state.activeParticipantCount}/${PhoneNumberUtils.MAX_GROUP_PARTICIPANTS})"
                            } else {
                                state.peerName.ifBlank {
                                    PhoneNumberUtils.formatForDisplay(state.peerPhone)
                                }
                            }
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = callStatusSubtitle(state),
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontFamily = JetBrainsMonoFamily
                                ),
                                color = Color(0xFF6EE7B7)
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (canAddMore) {
                                IconButton(
                                    onClick = { showAddParticipantSheet = true },
                                    modifier = Modifier.testTag("call_add_participant_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PersonAdd,
                                        contentDescription = "Odam qoʻshish",
                                        tint = Color(0xFF6EE7B7)
                                    )
                                }
                            }
                            IconButton(
                                onClick = onSwitchCamera,
                                modifier = Modifier.testTag("call_switch_camera_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Cameraswitch,
                                    contentDescription = "Kamerani aylantirish",
                                    tint = Color.White
                                )
                            }
                        }
                    }
                }
            } else {
                // Audio or Incoming Call Header + Group Audio Roster
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = Color(0xFF10B981).copy(alpha = 0.18f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (state.callType == CallType.VIDEO) {
                                        Icons.Rounded.Videocam
                                    } else if (activeOrRingingRemotes.size > 1) {
                                        Icons.Rounded.Group
                                    } else {
                                        Icons.Rounded.Call
                                    },
                                    contentDescription = null,
                                    tint = Color(0xFF6EE7B7),
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (state.callType == CallType.VIDEO) {
                                        "Video telefon"
                                    } else if (activeOrRingingRemotes.size > 1) {
                                        "Guruh (${state.activeParticipantCount}/10)"
                                    } else {
                                        "Oddiy telefon"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Color(0xFF6EE7B7)
                                )
                            }
                        }

                        if (canAddMore) {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Color(0xFF10B981).copy(alpha = 0.25f),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .clickable { showAddParticipantSheet = true }
                                    .testTag("call_add_participant_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Add,
                                        contentDescription = "Odam qoʻshish",
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "Odam qoʻshish",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    if (activeOrRingingRemotes.size <= 1 || state.phase == CallPhase.INCOMING) {
                        PulsingCallAvatar(
                            label = state.peerName.firstOrNull()?.uppercaseChar()?.toString() ?: "+",
                            isPulsing = state.phase == CallPhase.INCOMING ||
                                state.phase == CallPhase.RINGING ||
                                state.phase == CallPhase.DIALING
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = state.peerName.ifBlank {
                                PhoneNumberUtils.formatForDisplay(state.peerPhone)
                            },
                            style = MaterialTheme.typography.headlineMedium,
                            color = Color.White,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = PhoneNumberUtils.formatForDisplay(state.peerPhone),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = JetBrainsMonoFamily
                            ),
                            color = Color.White.copy(alpha = 0.72f)
                        )
                    } else {
                        // Group Audio Call Participant Cards (up to 10 people)
                        Text(
                            text = "Guruh suhbati (${state.activeParticipantCount}/10)",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White
                        )
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                        ) {
                            items(activeOrRingingRemotes, key = { it.phoneNumber }) { p ->
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = Color.White.copy(alpha = 0.1f)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .width(116.dp)
                                            .padding(12.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(52.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (p.status == ParticipantStatus.JOINED) {
                                                        Color(0xFF059669)
                                                    } else {
                                                        WarningAmber.copy(alpha = 0.6f)
                                                    }
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = p.displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "+",
                                                style = MaterialTheme.typography.titleLarge,
                                                color = Color.White
                                            )
                                        }
                                        Text(
                                            text = p.displayName,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = when {
                                                p.isConnectedMedia -> "Gaplashmoqda"
                                                p.status == ParticipantStatus.JOINED -> "Ulanmoqda…"
                                                else -> "Chaqirilmoqda…"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (p.isConnectedMedia) Color(0xFF6EE7B7) else WarningAmber
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = callStatusSubtitle(state),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = JetBrainsMonoFamily
                        ),
                        color = if (state.phase == CallPhase.CONNECTED) {
                            Color(0xFF34D399)
                        } else {
                            Color.White.copy(alpha = 0.85f)
                        }
                    )
                }
            }

            // Bottom Controls
            if (state.phase == CallPhase.INCOMING) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 28.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CallActionCircleButton(
                        icon = Icons.Rounded.CallEnd,
                        label = "Toʻxtatish",
                        containerColor = CallEndRed,
                        contentColor = Color.White,
                        sizeDp = 74,
                        onClick = onDecline,
                        modifier = Modifier.testTag("incoming_decline_button")
                    )

                    CallActionCircleButton(
                        icon = if (state.callType == CallType.VIDEO) {
                            Icons.Rounded.Videocam
                        } else {
                            Icons.Rounded.Call
                        },
                        label = "Koʻtarish",
                        containerColor = CallAcceptGreen,
                        contentColor = Color.White,
                        sizeDp = 74,
                        onClick = onAnswer,
                        modifier = Modifier.testTag("incoming_answer_button")
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(30.dp),
                    color = Color.Black.copy(alpha = if (isVideoActive) 0.58f else 0.35f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp, horizontal = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CallActionCircleButton(
                                icon = if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                label = if (state.isMuted) "Oʻchiq" else "Mikrofon",
                                containerColor = if (state.isMuted) {
                                    Color.White
                                } else {
                                    Color.White.copy(alpha = 0.16f)
                                },
                                contentColor = if (state.isMuted) Color.Black else Color.White,
                                sizeDp = 54,
                                onClick = onToggleMute,
                                modifier = Modifier.testTag("call_mute_button")
                            )

                            if (state.callType == CallType.VIDEO) {
                                CallActionCircleButton(
                                    icon = if (state.isCameraEnabled) {
                                        Icons.Rounded.Videocam
                                    } else {
                                        Icons.Rounded.VideocamOff
                                    },
                                    label = "Kamera",
                                    containerColor = if (!state.isCameraEnabled) {
                                        Color.White
                                    } else {
                                        Color.White.copy(alpha = 0.16f)
                                    },
                                    contentColor = if (!state.isCameraEnabled) {
                                        Color.Black
                                    } else {
                                        Color.White
                                    },
                                    sizeDp = 54,
                                    onClick = onToggleCamera,
                                    modifier = Modifier.testTag("call_camera_button")
                                )
                            }

                            CallActionCircleButton(
                                icon = if (state.isSpeakerOn) {
                                    Icons.AutoMirrored.Rounded.VolumeUp
                                } else {
                                    Icons.Rounded.PhoneInTalk
                                },
                                label = if (state.isSpeakerOn) {
                                    "Diktafon (katta)"
                                } else {
                                    "Diktafon"
                                },
                                containerColor = if (state.isSpeakerOn) {
                                    Color(0xFF10B981)
                                } else {
                                    Color.White.copy(alpha = 0.16f)
                                },
                                contentColor = Color.White,
                                sizeDp = 54,
                                onClick = onToggleSpeaker,
                                modifier = Modifier.testTag("call_speaker_button")
                            )

                            if (canAddMore) {
                                CallActionCircleButton(
                                    icon = Icons.Rounded.Add,
                                    label = "Qoʻshish (+)",
                                    containerColor = Color(0xFF0284C7),
                                    contentColor = Color.White,
                                    sizeDp = 54,
                                    onClick = { showAddParticipantSheet = true },
                                    modifier = Modifier.testTag("call_plus_button")
                                )
                            }
                        }

                        CallActionCircleButton(
                            icon = Icons.Rounded.CallEnd,
                            label = "Tugatish",
                            containerColor = CallEndRed,
                            contentColor = Color.White,
                            sizeDp = 68,
                            onClick = onEndCall,
                            modifier = Modifier.testTag("call_end_button")
                        )
                    }
                }
            }
        }
    }

    if (showAddParticipantSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddParticipantSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            AddParticipantSheetContent(
                currentCount = state.activeParticipantCount,
                alreadyInCallPhones = state.participants.filter {
                    it.status == ParticipantStatus.JOINED || it.status == ParticipantStatus.RINGING
                }.map { it.phoneNumber }.toSet() + state.myPhone,
                registeredUsers = registeredUsers,
                onInvite = { target ->
                    showAddParticipantSheet = false
                    onAddParticipant(target)
                }
            )
        }
    }
}

@Composable
private fun VideoCallStage(
    state: ActiveCallState,
    localVideoTrack: VideoTrack?,
    remoteVideoTracks: Map<String, VideoTrack>,
    remoteParticipants: List<CallParticipant>,
    eglContext: EglBase.Context
) {
    if (remoteParticipants.size <= 1) {
        val singleRemote = remoteParticipants.firstOrNull()
        val singleRemoteTrack = singleRemote?.let { remoteVideoTracks[it.phoneNumber] }

        Box(modifier = Modifier.fillMaxSize()) {
            if (singleRemoteTrack != null) {
                TrackVideoSurface(
                    videoTrack = singleRemoteTrack,
                    eglContext = eglContext,
                    isMirror = false,
                    isMediaOverlay = false,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // Waiting for remote video frame
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        PulsingCallAvatar(
                            label = (singleRemote?.displayName ?: state.peerName)
                                .firstOrNull()?.uppercaseChar()?.toString() ?: "+",
                            isPulsing = state.phase != CallPhase.CONNECTED
                        )
                        Text(
                            text = if (state.phase == CallPhase.CONNECTED) {
                                "Kamera tasviri kutilmoqda…"
                            } else {
                                "Video ulanmoqda…"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = Color.White.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            if (state.isCameraEnabled && localVideoTrack != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(top = 82.dp, end = 16.dp)
                        .size(width = 112.dp, height = 160.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .border(2.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(18.dp))
                ) {
                    TrackVideoSurface(
                        videoTrack = localVideoTrack,
                        eglContext = eglContext,
                        isMirror = state.isFrontCamera,
                        isMediaOverlay = true,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    } else {
        // Multi-party Group Video Grid (up to 10 participants including self!)
        val gridColumns = if (remoteParticipants.size <= 3) 2 else 2
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(top = 74.dp, bottom = 190.dp, start = 12.dp, end = 12.dp)
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(gridColumns),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if (state.isCameraEnabled && localVideoTrack != null) {
                    item(key = "self_tile") {
                        VideoGridTile(
                            name = "Siz",
                            statusText = "Onlayn",
                            videoTrack = localVideoTrack,
                            eglContext = eglContext,
                            isMirror = state.isFrontCamera
                        )
                    }
                }
                items(remoteParticipants, key = { it.phoneNumber }) { participant ->
                    val track = remoteVideoTracks[participant.phoneNumber]
                    val statusText = when {
                        track != null -> "Jonli video"
                        participant.status == ParticipantStatus.JOINED -> "Ulanmoqda…"
                        else -> "Chaqirilmoqda…"
                    }
                    VideoGridTile(
                        name = participant.displayName,
                        statusText = statusText,
                        videoTrack = track,
                        eglContext = eglContext,
                        isMirror = false
                    )
                }
            }
        }
    }
}

@Composable
private fun VideoGridTile(
    name: String,
    statusText: String,
    videoTrack: VideoTrack?,
    eglContext: EglBase.Context,
    isMirror: Boolean
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.85f)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF13222A))
            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
    ) {
        if (videoTrack != null) {
            TrackVideoSurface(
                videoTrack = videoTrack,
                eglContext = eglContext,
                isMirror = isMirror,
                isMediaOverlay = false,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF059669)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = name.firstOrNull()?.uppercaseChar()?.toString() ?: "+",
                        style = MaterialTheme.typography.headlineSmall,
                        color = Color.White
                    )
                }
            }
        }

        Surface(
            color = Color.Black.copy(alpha = 0.58f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFF6EE7B7)
                )
            }
        }
    }
}

@Composable
private fun TrackVideoSurface(
    videoTrack: VideoTrack?,
    eglContext: EglBase.Context,
    isMirror: Boolean,
    isMediaOverlay: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val renderer = remember(isMediaOverlay) {
        SurfaceViewRenderer(context).apply {
            init(eglContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setZOrderMediaOverlay(isMediaOverlay)
            setEnableHardwareScaler(true)
        }
    }

    renderer.setMirror(isMirror)

    DisposableEffect(renderer, videoTrack) {
        if (videoTrack != null) {
            try {
                videoTrack.addSink(renderer)
            } catch (_: Exception) {
            }
        }
        onDispose {
            if (videoTrack != null) {
                try {
                    videoTrack.removeSink(renderer)
                } catch (_: Exception) {
                }
            }
        }
    }

    DisposableEffect(renderer) {
        onDispose {
            try {
                renderer.release()
            } catch (_: Exception) {
            }
        }
    }

    AndroidView(
        factory = { renderer },
        modifier = modifier
    )
}

@Composable
private fun AddParticipantSheetContent(
    currentCount: Int,
    alreadyInCallPhones: Set<String>,
    registeredUsers: List<UserProfile>,
    onInvite: (String) -> Unit
) {
    var selectedCountry by remember { mutableStateOf(CountryOption.UZB) }
    var digits by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    val availableUsers = remember(registeredUsers, alreadyInCallPhones) {
        registeredUsers.filter { !alreadyInCallPhones.contains(it.phoneNumber) }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Qoʻngʻiroqqa odam qoʻshish ($currentCount/${PhoneNumberUtils.MAX_GROUP_PARTICIPANTS})",
            style = MaterialTheme.typography.titleLarge
        )
        Text(
            text = "10 tagacha odamni bir vaqtda ulab gaplashing",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CountryOption.entries.forEach { country ->
                val selected = country == selectedCountry
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { selectedCountry = country }
                ) {
                    Text(
                        text = "${country.flagEmoji} ${country.dialPrefix}",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontFamily = JetBrainsMonoFamily
                        ),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = digits,
                onValueChange = {
                    digits = it.filter { ch -> ch.isDigit() }.take(12)
                    error = null
                },
                label = { Text("Raqamni yozing") },
                prefix = {
                    Text(
                        text = "${selectedCountry.dialPrefix} ",
                        fontFamily = JetBrainsMonoFamily
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier
                    .weight(1f)
                    .testTag("add_participant_phone_input")
            )
            Button(
                onClick = {
                    val full = PhoneNumberUtils.buildFullNumber(selectedCountry, digits)
                    if (!PhoneNumberUtils.isValidNumber(full)) {
                        error = "Toʻgʻri raqam kiriting"
                    } else {
                        onInvite(full)
                    }
                },
                modifier = Modifier.height(54.dp)
            ) {
                Text("Qoʻshish")
            }
        }

        if (error != null) {
            Text(
                text = error.orEmpty(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium
            )
        }

        if (availableUsers.isNotEmpty()) {
            Text(
                text = "Roʻyxatdagi foydalanuvchilar:",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            LazyColumn(
                modifier = Modifier.height(180.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(availableUsers, key = { it.phoneNumber }) { user ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onInvite(user.phoneNumber) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = user.displayName,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = PhoneNumberUtils.formatForDisplay(user.phoneNumber),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = JetBrainsMonoFamily
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "Qoʻshish",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PulsingCallAvatar(label: String, isPulsing: Boolean) {
    val transition = rememberInfiniteTransition(label = "ring_pulse")
    val pulseScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (isPulsing) 1.24f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )

    Box(contentAlignment = Alignment.Center) {
        if (isPulsing) {
            Box(
                modifier = Modifier
                    .size(126.dp)
                    .scale(pulseScale)
                    .clip(CircleShape)
                    .background(Color(0xFF10B981).copy(alpha = 0.18f))
            )
        }
        Box(
            modifier = Modifier
                .size(104.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        colors = listOf(Color(0xFF059669), Color(0xFF0D9488))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                color = Color.White
            )
        }
    }
}

@Composable
private fun CallActionCircleButton(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    sizeDp: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(CircleShape)
                .background(containerColor)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size((sizeDp * 0.45f).dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.9f),
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

private fun callStatusSubtitle(state: ActiveCallState): String {
    return when (state.phase) {
        CallPhase.DIALING -> state.statusMessage.ifBlank { "Raqam tekshirilmoqda…" }
        CallPhase.RINGING -> "Chaqirilmoqda… (dud-dud)"
        CallPhase.INCOMING -> if (state.callType == CallType.VIDEO) {
            "Video qoʻngʻiroq kelmoqda…"
        } else {
            "Qoʻngʻiroq kelmoqda…"
        }
        CallPhase.CONNECTING -> "Ulanmoqda…"
        CallPhase.CONNECTED -> {
            val modeLabel = if (state.isSpeakerOn) "Diktafon" else "Oddiy ovoz"
            "${formatDuration(state.elapsedSeconds)} • $modeLabel"
        }
        CallPhase.ENDED, CallPhase.IDLE -> ""
    }
}
