package com.khahish.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.PowerManager
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cached
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.delay
import io.agora.rtc2.video.VideoCanvas


@Composable
fun KhahishCallScreen(
    call: KhahishCall,
    isIncoming: Boolean,
    onExit: () -> Unit,
    autoAcceptIncoming: Boolean = false
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val repository = remember { KhahishCallRepository() }
    val currentUid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()

    var currentCall by remember(call.id) { mutableStateOf(call) }
    var statusText by remember(call.id) {
        mutableStateOf(if (isIncoming) "Incoming call" else "Calling…")
    }
    var errorText by remember(call.id) { mutableStateOf("") }
    var isJoined by remember(call.id) { mutableStateOf(false) }
    var isMuted by remember(call.id) { mutableStateOf(false) }
    var isOnHold by remember(call.id) { mutableStateOf(false) }
    var networkTrouble by remember(call.id) { mutableStateOf(false) }
    var cameraEnabled by remember(call.id) { mutableStateOf(true) }
    var selectedAudioRoute by remember(call.id) { mutableStateOf(if (call.isVideo) "speaker" else "earpiece") }
    var audioRouteMenuExpanded by remember(call.id) { mutableStateOf(false) }
    var callOptionsExpanded by remember(call.id) { mutableStateOf(false) }
    var showAddCallDialog by remember(call.id) { mutableStateOf(false) }
    var availableCallContacts by remember(call.id) { mutableStateOf(emptyList<Pair<String, String>>()) }
    var selectedCallContacts by remember(call.id) { mutableStateOf(emptySet<String>()) }
    var addingCallParticipants by remember(call.id) { mutableStateOf(false) }
    var credentials by remember(call.id) { mutableStateOf<AgoraRtcCredentials?>(null) }
    var session by remember(call.id) { mutableStateOf<KhahishAgoraSession?>(null) }
    var connectionStarted by remember(call.id) { mutableStateOf(false) }
    var remoteUid by remember(call.id) { mutableStateOf<Int?>(null) }
    var remoteUids by remember(call.id) { mutableStateOf(emptySet<Int>()) }
    var peerPhotoUrl by remember(call.id) { mutableStateOf("") }
    var peerIsOnline by remember(call.id) { mutableStateOf(false) }
    var callElapsedSeconds by remember(call.id) { mutableIntStateOf(0) }
    var isMinimized by remember(call.id) { mutableStateOf(false) }
    var selectedBeautyFilter by remember(call.id) { mutableStateOf("Natural") }
    var showBeautyFilters by remember(call.id) { mutableStateOf(false) }
    val latestSession by rememberUpdatedState(session)
    val networkTone = remember(call.id) { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70) }

    DisposableEffect(networkTone) {
        onDispose {
            try { networkTone.stopTone(); networkTone.release() } catch (_: Exception) { }
        }
    }

    LaunchedEffect(networkTrouble, call.isVideo) {
        if (networkTrouble && !call.isVideo) {
            while (true) {
                networkTone.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
                delay(1_500)
            }
        } else {
            networkTone.stopTone()
        }
    }

    fun finishCallLocally() {
        session?.leave()
        KhahishCallForegroundService.stop(context)
        onExit()
    }

    LaunchedEffect(session, selectedBeautyFilter) {
        session?.setBeautyFilter(selectedBeautyFilter)
    }

    val peerUid = if (isIncoming) currentCall.callerUid else currentCall.calleeUid
    val displayName = if (isIncoming) currentCall.callerName else currentCall.calleeName
    val isConnected = isJoined && remoteUids.isNotEmpty()

    val requiredPermissions = remember(call.isVideo) {
        if (call.isVideo) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
    }

    fun permissionsGranted(): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun requestCredentialsAndJoin() {
        statusText = "Connecting securely…"
        errorText = ""
        KhahishCallForegroundService.start(context, currentCall, currentCall.isVideo)
        KhahishAgoraTokenClient.requestToken(
            currentCall.id,
            currentCall.channelName,
            onSuccess = { token ->
                credentials = token
                val rtc = KhahishAgoraSession(
                    context = context,
                    credentials = token,
                    isVideoCall = currentCall.isVideo,
                    onJoined = { isJoined = true; networkTrouble = false; statusText = "Connected"; errorText = "" },
                    onRemoteUserJoined = { uid -> remoteUid = uid; statusText = "Connected"; errorText = "" },
                    onRemoteUserLeft = { statusText = "The other person left the call" },
                    onFailure = { message -> statusText = "Connection failed"; errorText = message },
                    onNetworkTroubleChanged = { troubled ->
                networkTrouble = troubled
                statusText = if (troubled) "Connecting…" else if (isJoined) "Connected" else statusText
            },
            onTokenRenewalFailure = { message ->
                        if (isJoined) {
                            statusText = "Connected"
                            errorText = "Your call is still connected, but its calling credentials could not be renewed. Check the calling server configuration for longer calls."
                        } else {
                            statusText = "Connection failed"
                            errorText = message
                        }
                    }
                )
                session = rtc
                KhahishCallForegroundService.retainSession(rtc)
                rtc.setAudioRoute(selectedAudioRoute)
                rtc.join()
            },
            onError = { message -> statusText = "Connection failed"; errorText = message }
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) requestCredentialsAndJoin()
        else {
            connectionStarted = false
            errorText = if (call.isVideo) {
                "Microphone and camera permissions are required."
            } else {
                "Microphone permission is required."
            }
        }
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            selectedAudioRoute = "bluetooth"
            session?.setAudioRoute("bluetooth")
        }
    }

    fun connectIfAllowed() {
        if (connectionStarted) return
        connectionStarted = true
        if (permissionsGranted()) {
            requestCredentialsAndJoin()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    DisposableEffect(peerUid) {
        if (peerUid.isBlank()) {
            onDispose { }
        } else {
            val registration = FirebaseFirestore.getInstance()
                .collection("publicProfiles")
                .document(peerUid)
                .addSnapshotListener { snapshot, _ ->
                    peerPhotoUrl = snapshot?.getString("photoUrl").orEmpty()
                    peerIsOnline = snapshot?.getBoolean("isOnline") == true &&
                        snapshot.getBoolean("onlineStatusVisible") != false
                }
            onDispose { registration.remove() }
        }
    }

    LaunchedEffect(peerIsOnline, isIncoming, currentCall.status, currentCall.calleeRingingAt) {
        if (!isIncoming && currentCall.status == "ringing") {
            statusText = if (peerIsOnline || currentCall.calleeRingingAt > 0L) "Ringing" else "Calling…"
        }
    }

    DisposableEffect(call.id) {
        val registration = repository.listenToCall(call.id) { updated ->
            if (updated != null) {
                currentCall = updated
                when (updated.status) {
                    "accepted" -> {
                        KhahishMessagingService.cancelIncomingCallNotification(context, call.id)
                        statusText = if (isJoined) "Connected" else "Connecting audio…"
                        if (!isIncoming && session == null && !connectionStarted) connectIfAllowed()
                    }
                    "rejected" -> { KhahishMessagingService.cancelIncomingCallNotification(context, call.id); errorText = ""; statusText = "Call declined"; finishCallLocally() }
                    "ended" -> { KhahishMessagingService.cancelIncomingCallNotification(context, call.id); errorText = ""; statusText = "Call ended"; finishCallLocally() }
                    "missed" -> { KhahishMessagingService.cancelIncomingCallNotification(context, call.id); errorText = ""; statusText = "Missed call"; finishCallLocally() }
                    "ringing" -> statusText = if (isIncoming) "Incoming call" else if (peerIsOnline || updated.calleeRingingAt > 0L) "Ringing" else "Calling…"
                }
            }
        }
        onDispose {
            // Do not tear down Agora when the Activity/UI leaves the foreground.
            // The foreground service retains the live session until the call is explicitly ended.
            registration.remove()
        }
    }

    LaunchedEffect(call.id, isIncoming, currentCall.status) {
        if (isIncoming && currentCall.status == "ringing" && currentCall.calleeRingingAt == 0L) {
            repository.markCalleeRinging(call.id) { message -> errorText = message }
        }
    }

    LaunchedEffect(call.id, autoAcceptIncoming, currentCall.status) {
        if (autoAcceptIncoming && isIncoming &&
            (currentCall.status == "ringing" || currentCall.status == "accepted")
        ) {
            if (currentCall.status == "ringing") {
                repository.acceptCall(call.id) { message ->
                    errorText = message
                    statusText = "Could not answer"
                }
            }
            connectIfAllowed()
        }
    }

    DisposableEffect(call.id, selectedAudioRoute, isJoined, call.isVideo) {
        var proximityLock: PowerManager.WakeLock? = null
        if (!call.isVideo && isJoined && selectedAudioRoute == "earpiece") {
            try {
                val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityLock = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Khahish:CallProximity").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            } catch (_: Exception) { proximityLock = null }
        }
        onDispose {
            try { if (proximityLock?.isHeld == true) proximityLock?.release() } catch (_: Exception) { }
        }
    }

    BackHandler(enabled = !isMinimized) {
        isMinimized = true
    }

    LaunchedEffect(call.id, isIncoming, currentCall.status) {
        if (!isIncoming && currentCall.status == "ringing") {
            delay(45_000)
            if (currentCall.status == "ringing") {
                repository.markMissed(call.id) { errorText = it }
            }
        }
    }

    LaunchedEffect(call.id, currentCall.status, currentCall.acceptedAt, currentCall.updatedAt, isConnected) {
        val connectedAt = currentCall.acceptedAt.takeIf { it > 0L } ?: currentCall.updatedAt
        if (isConnected && currentCall.status == "accepted" && connectedAt > 0L) {
            while (currentCall.status == "accepted") {
                callElapsedSeconds = ((System.currentTimeMillis() - connectedAt)
                    .coerceAtLeast(0L) / 1000L).toInt()
                delay(1_000)
            }
        } else {
            callElapsedSeconds = 0
        }
    }

    if (!isMinimized) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (currentCall.isVideo) "KHAHISH  •  VIDEO CALL" else "KHAHISH  •  VOICE CALL",
                modifier = Modifier.weight(1f),
                color = colors.onSurfaceVariant,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 2.sp
            )
            Box {
                IconButton(onClick = { callOptionsExpanded = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More call options", tint = colors.onSurface)
                }
                DropdownMenu(expanded = callOptionsExpanded, onDismissRequest = { callOptionsExpanded = false }) {
                    DropdownMenuItem(text = { Text("Audio Devices") }, onClick = {
                        callOptionsExpanded = false
                        audioRouteMenuExpanded = true
                    })
                    if (isJoined && !call.isVideo && currentCall.participants.size < 6) {
                        DropdownMenuItem(
                            text = { Text("Add Call") },
                            leadingIcon = { Icon(Icons.Default.PersonAdd, null) },
                            onClick = {
                                callOptionsExpanded = false
                                val uid = FirebaseAuth.getInstance().currentUser?.uid.orEmpty()
                                if (uid.isBlank()) {
                                    errorText = "Please sign in again."
                                } else {
                                    FirebaseFirestore.getInstance().collection("chats")
                                        .whereArrayContains("members", uid)
                                        .get()
                                        .addOnSuccessListener { snapshot ->
                                            availableCallContacts = snapshot.documents.mapNotNull { document ->
                                                if (document.getBoolean("isGroup") == true) return@mapNotNull null
                                                val members = (document.get("members") as? List<*>)?.filterIsInstance<String>().orEmpty()
                                                if (members.size != 2 || uid !in members) return@mapNotNull null
                                                val peerUid = members.firstOrNull { it != uid } ?: return@mapNotNull null
                                                if (peerUid in currentCall.participants) return@mapNotNull null
                                                val names = document.get("memberNames") as? Map<*, *>
                                                val name = names?.get(peerUid) as? String ?: "Khahish User"
                                                peerUid to name
                                            }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
                                            selectedCallContacts = emptySet()
                                            showAddCallDialog = true
                                        }
                                        .addOnFailureListener { error ->
                                            errorText = error.message ?: "Unable to load your contacts."
                                        }
                                }
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(42.dp))

        Box(
            modifier = Modifier
                .size(226.dp)
                .border(4.dp, colors.primary, CircleShape)
                .padding(7.dp)
                .clip(CircleShape)
                .background(colors.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (peerPhotoUrl.isNotBlank()) {
                AsyncImage(
                    model = peerPhotoUrl,
                    contentDescription = "$displayName profile picture",
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                    contentScale = ContentScale.Crop
                )
            } else {
                Text(
                    displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                    color = colors.onSurface,
                    fontSize = 76.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        Text(
            displayName.ifBlank { "Khahish user" },
            color = colors.onBackground,
            fontSize = 27.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2
        )

        if (currentCall.participants.size > 2) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Group call · ${currentCall.participants.size} people",
                color = colors.onSurfaceVariant,
                fontSize = 12.sp
            )
        }

        Spacer(Modifier.height(12.dp))

        if (isConnected && !networkTrouble) {
            Text(
                formatKhahishCallDuration(callElapsedSeconds),
                color = colors.onSurfaceVariant,
                fontSize = 19.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(6.dp))
            Text("Connected", color = colors.primary, fontSize = 13.sp)
        } else {
            Text(if (networkTrouble) "Connecting…" else statusText, color = colors.onSurfaceVariant, fontSize = 15.sp)
        }

        if (call.isVideo && credentials != null) {
            Spacer(Modifier.height(18.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 300.dp, max = 430.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color.Black)
            ) {
                if (remoteUid != null) {
                    key(call.id, remoteUid) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { viewContext ->
                                SurfaceView(viewContext).also { surface ->
                                    session?.setupRemoteVideo(surface, remoteUid!!)
                                }
                            },
                        )
                    }
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Waiting for the other person's video…", color = Color.White, textAlign = TextAlign.Center)
                    }
                }
                if (call.isVideo) Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .width(112.dp)
                        .height(158.dp)
                        .border(2.dp, colors.primary, RoundedCornerShape(16.dp)),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.DarkGray,
                    shadowElevation = 8.dp
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            SurfaceView(viewContext).also { surface -> session?.setupLocalVideo(surface) }
                        },
                    )
                }
                if (call.isVideo) {
                    Row(
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(shape = CircleShape, color = Color(0x99000000),
                            onClick = { session?.switchCamera() }) {
                            Icon(Icons.Default.Cached, "Switch camera", tint = Color.White,
                                modifier = Modifier.padding(11.dp).size(22.dp))
                        }
                        Box {
                            Surface(shape = CircleShape, color = Color(0x99000000),
                                onClick = { showBeautyFilters = true }) {
                                Text("✨ Filters", Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            DropdownMenu(expanded = showBeautyFilters,
                                onDismissRequest = { showBeautyFilters = false }) {
                                listOf("Natural", "Soft Skin", "Glow", "Rosy", "Smooth Plus").forEach { filter ->
                                    DropdownMenuItem(
                                        text = {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(filter, Modifier.weight(1f))
                                                if (selectedBeautyFilter == filter)
                                                    Icon(Icons.Default.Check, "Selected", tint = colors.primary)
                                            }
                                        },
                                        onClick = {
                                            selectedBeautyFilter = filter
                                            session?.setBeautyFilter(filter)
                                            showBeautyFilters = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (errorText.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            Text(
                errorText,
                color = colors.error,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }

        Spacer(Modifier.weight(1f))

        if (isIncoming && currentUid in currentCall.pendingUids) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        repository.rejectCall(call.id) { errorText = it }
                        onExit()
                    },
                    modifier = Modifier.weight(1f).height(54.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.error)
                ) { Text("Decline") }
                Button(
                    onClick = {
                        repository.acceptCall(call.id) { errorText = it }
                        connectIfAllowed()
                    },
                    modifier = Modifier.weight(1f).height(54.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
                ) { Text("Accept") }
            }
        } else if (isJoined) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CallControlButton(
                    icon = if (isOnHold) Icons.Default.PlayArrow else Icons.Default.Pause,
                    label = if (isOnHold) "Resume" else "Hold",
                    background = if (isOnHold) colors.primaryContainer else colors.surfaceVariant,
                    onClick = {
                        isOnHold = !isOnHold
                        session?.setOnHold(isOnHold)
                        if (!isOnHold) session?.setMicrophoneMuted(isMuted)
                    }
                )
                CallControlButton(
                    icon = if (isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    label = if (isMuted) "Unmute" else "Mute",
                    background = colors.surfaceVariant,
                    onClick = {
                        isMuted = !isMuted
                        session?.setMicrophoneMuted(isMuted)
                    }
                )
                if (call.isVideo) {
                    CallControlButton(
                        icon = if (cameraEnabled) Icons.Default.Videocam else Icons.Default.VideocamOff,
                        label = "Camera",
                        background = colors.surfaceVariant,
                        onClick = {
                            cameraEnabled = !cameraEnabled
                            session?.setCameraEnabled(cameraEnabled)
                        }
                    )
                }
                Box {
                    CallControlButton(
                        icon = when (selectedAudioRoute) {
                            "speaker" -> Icons.Default.VolumeUp
                            "bluetooth" -> Icons.Default.Bluetooth
                            else -> Icons.Default.VolumeOff
                        },
                        label = "Audio output",
                        background = colors.surfaceVariant,
                        onClick = { audioRouteMenuExpanded = true }
                    )
                    DropdownMenu(expanded = audioRouteMenuExpanded, onDismissRequest = { audioRouteMenuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text("Earpiece") },
                            leadingIcon = { Icon(Icons.Default.PhoneAndroid, null) },
                            trailingIcon = { if (selectedAudioRoute == "earpiece") Icon(Icons.Default.Check, null, tint = colors.primary) },
                            onClick = { selectedAudioRoute = "earpiece"; session?.setAudioRoute("earpiece"); audioRouteMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text("Phone Speaker") },
                            leadingIcon = { Icon(Icons.Default.VolumeUp, null) },
                            trailingIcon = { if (selectedAudioRoute == "speaker") Icon(Icons.Default.Check, null, tint = colors.primary) },
                            onClick = { selectedAudioRoute = "speaker"; session?.setAudioRoute("speaker"); audioRouteMenuExpanded = false }
                        )
                        if (hasKhahishBluetoothAudio(context)) {
                            DropdownMenuItem(
                                text = { Text("Bluetooth") },
                                leadingIcon = { Icon(Icons.Default.Bluetooth, null) },
                                trailingIcon = { if (selectedAudioRoute == "bluetooth") Icon(Icons.Default.Check, null, tint = colors.primary) },
                                onClick = {
                                audioRouteMenuExpanded = false
                                if (Build.VERSION.SDK_INT >= 31 &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                } else {
                                    selectedAudioRoute = "bluetooth"
                                    session?.setAudioRoute("bluetooth")
                                }
                            }
                            )
                        }
                    }
                }
                CallControlButton(
                    icon = Icons.Default.CallEnd,
                    label = "End",
                    background = colors.error,
                    iconTint = colors.onError,
                    onClick = {
                        repository.endCall(call.id) { errorText = it }
                        finishCallLocally()
                    }
                )
            }
        } else {
            CircularProgressIndicator(color = colors.primary)
            Spacer(Modifier.height(16.dp))
            Text(statusText, color = colors.onSurfaceVariant, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    repository.endCall(call.id) { errorText = it }
                    finishCallLocally()
                },
                colors = ButtonDefaults.buttonColors(containerColor = colors.error)
            ) { Text("Cancel call") }
        }
    }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().background(colors.background).statusBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.Top
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = Color(0xFF18A889),
                shadowElevation = 8.dp
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(shape = CircleShape, color = Color.White.copy(alpha = 0.18f)) {
                        Icon(Icons.Default.Call, null, tint = Color.White, modifier = Modifier.padding(11.dp).size(22.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(displayName.ifBlank { "Khahish user" }, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text(
                            if (isConnected) "Voice call · " + formatKhahishCallDuration(callElapsedSeconds) else statusText,
                            color = Color.White.copy(alpha = 0.9f), fontSize = 12.sp
                        )
                    }
                    TextButton(onClick = { isMinimized = false }) {
                        Text("Return to call", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("Call is continuing. Use Return to call to open the controls.", color = colors.onSurfaceVariant, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = {
                    repository.endCall(call.id) { errorText = it }
                    finishCallLocally()
                },
                modifier = Modifier.align(Alignment.End)
            ) { Text("End call", color = colors.error) }
        }
    }

    if (showAddCallDialog) {
        val maximumNewPeople = (6 - currentCall.participants.size).coerceAtLeast(0)
        AlertDialog(
            onDismissRequest = {
                if (!addingCallParticipants) showAddCallDialog = false
            },
            title = { Text("Add people to call") },
            text = {
                Column {
                    Text(
                        "Choose up to $maximumNewPeople more people. A call can have 6 participants total.",
                        color = colors.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    if (availableCallContacts.isEmpty()) {
                        Text("No additional contacts found. Start a private chat with someone first.")
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                            items(availableCallContacts, key = { it.first }) { contact ->
                                val selected = contact.first in selectedCallContacts
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        selectedCallContacts = if (selected) {
                                            selectedCallContacts - contact.first
                                        } else if (selectedCallContacts.size < maximumNewPeople) {
                                            selectedCallContacts + contact.first
                                        } else {
                                            errorText = "A group call can have only 6 people total."
                                            selectedCallContacts
                                        }
                                    }.padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = selected,
                                        onCheckedChange = { checked ->
                                            selectedCallContacts = if (checked) {
                                                if (selectedCallContacts.size < maximumNewPeople) selectedCallContacts + contact.first
                                                else selectedCallContacts
                                            } else selectedCallContacts - contact.first
                                        }
                                    )
                                    Text(contact.second, color = colors.onSurface)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedCallContacts.isNotEmpty() && !addingCallParticipants,
                    onClick = {
                        addingCallParticipants = true
                        val selected = availableCallContacts.filter { it.first in selectedCallContacts }
                        repository.addParticipants(
                            callId = call.id,
                            newParticipants = selected,
                            onSuccess = {
                                addingCallParticipants = false
                                showAddCallDialog = false
                                selectedCallContacts = emptySet()
                            },
                            onError = { message ->
                                addingCallParticipants = false
                                errorText = message
                            }
                        )
                    }
                ) {
                    if (addingCallParticipants) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text("Add to call")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !addingCallParticipants,
                    onClick = { showAddCallDialog = false }
                ) { Text("Cancel") }
            }
        )
    }

}

@Composable
private fun CallControlButton(
    icon: ImageVector,
    label: String,
    background: Color,
    iconTint: Color? = null,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier.size(62.dp),
            shape = CircleShape,
            color = background,
            onClick = onClick
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = label, tint = iconTint ?: MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(27.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
    }
}

private fun hasKhahishBluetoothAudio(context: Context): Boolean = try {
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
        device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            (Build.VERSION.SDK_INT >= 31 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
    }
} catch (_: Exception) { false }

private fun formatKhahishCallDuration(totalSeconds: Int): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(java.util.Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(java.util.Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }
}
