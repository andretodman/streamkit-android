package com.pubfuse.streamkit.demo

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.pubfuse.streamkit.PFStreamKitRoom
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.SurfaceViewRenderer
import livekit.org.webrtc.VideoTrack

private val Accent = Color(0xFF7CF2C4)
private val Ink = Color(0xFF0B0C10)
private val Quiet = Color(0xFFA3A9B7)
private val DemoColors = darkColorScheme(primary = Accent, onPrimary = Ink, background = Ink, surface = Ink, error = Color(0xFFFF6B6B))

class MainActivity : ComponentActivity() {
    private val model: DemoViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) intent?.dataString?.let(model::openLink)
        setContent {
            MaterialTheme(DemoColors) {
                Surface(Modifier.fillMaxSize()) { if (model.joined != null) RoomScreen(model) else StartScreen(model) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val link = intent.dataString ?: return
        if (model.joined != null) model.leave()
        model.openLink(link)
    }
}

@Composable
private fun StartScreen(m: DemoViewModel) {
    val context = LocalContext.current
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) afterPermission?.invoke()
        else m.message = "Allow the camera and microphone in your phone's settings to go live."
    }
    val withCamera = { action: () -> Unit ->
        val needed = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) action()
        else { afterPermission = action; permissions.launch(needed.toTypedArray()) }
    }
    val open = { path: String -> context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DemoAccount.SERVER + path))) }

    Column(
        Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 480.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        val link = m.invitation
        if (link != null) {
            Heading(if (link.canPublish) "Join with your camera?" else "Watch this room?")
            Text(if (link.canPublish) "People in ${link.room.ifEmpty { "the room" }} will see and hear you." else link.room, color = Quiet)
            Action(if (link.canPublish) "Join" else "Watch now", m.busy) { if (link.canPublish) withCamera { m.acceptLink() } else m.acceptLink() }
            TextButton(onClick = m::forgetLink) { Text("Not now") }
        } else if (m.signedIn) {
            Heading("Go live now")
            Text("Your camera opens in a room of your own project. Only people with your link can watch.", color = Quiet)
            if (m.needsProject) {
                Text("You need a project first. The Free plan needs no card and stops at its limit. By creating a project you agree to the Stream Kit Terms and Privacy Policy.")
                Action("Create a free project", m.busy) { m.createProject() }
                Row {
                    TextButton(onClick = { open("/terms") }) { Text("Terms") }
                    TextButton(onClick = { open("/privacy") }) { Text("Privacy Policy") }
                }
            } else Action("Go live", m.busy) { withCamera { m.goLive() } }
        } else {
            var email by rememberSaveable { mutableStateOf("") }
            var password by remember { mutableStateOf("") }
            Heading("See yourself live in a minute")
            Text("Sign in with your Stream Kit account.", color = Quiet)
            Field(email, { email = it }, "Email", KeyboardType.Email)
            Field(password, { password = it }, "Password", KeyboardType.Password)
            Action("Sign in", m.busy || email.isBlank() || password.isEmpty()) { m.signIn(email, password) }
            TextButton(onClick = { open("/signup") }) { Text("Create a free account") }
        }
        m.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (link == null) {
            var pasted by rememberSaveable { mutableStateOf("") }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Got a room link?", fontWeight = FontWeight.SemiBold)
            Field(pasted, { pasted = it }, "Paste it here", KeyboardType.Uri)
            OutlinedButton(onClick = { m.openLink(pasted) }, enabled = pasted.isNotBlank()) { Text("Open room") }
            if (m.signedIn) TextButton(onClick = m::signOut) { Text("Sign out") }
        }
    }
}

@Composable
private fun RoomScreen(m: DemoViewModel) {
    val context = LocalContext.current
    val local by m.room.localVideo.collectAsState()
    val remote by m.room.remoteVideos.collectAsState()
    val people by m.room.participants.collectAsState()
    val state by m.room.state.collectAsState()
    val error by m.room.lastError.collectAsState()
    val micOff by m.room.micMuted.collectAsState()
    val cameraOff by m.room.cameraMuted.collectAsState()
    val publishing = m.joined?.canPublish == true
    BackHandler { m.leave() }
    val activity = context as? ComponentActivity
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state == "connected") Text(
                    if (publishing) "LIVE" else "WATCHING", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.background(Color(0xFFD92D3A), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 4.dp)
                )
                Text(
                    when {
                        state != "connected" -> "Disconnected"
                        people.size == 1 -> "1 other person here"
                        else -> "${people.size} others here"
                    }, color = Quiet
                )
            }
            if (m.recorded) Text("This room is being recorded.", color = MaterialTheme.colorScheme.error)
            (m.message ?: error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            local?.let { Video(it, mirror = m.frontCamera, Modifier.weight(1f)) }
            remote.forEach { key(it.sid) { Video(it.track, mirror = false, Modifier.weight(1f)) } }
            if (local == null && remote.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Nobody is sharing video yet.", color = Quiet) }
        }
        FlowRowButtons {
            if (publishing && state == "connected") {
                OutlinedButton(onClick = { m.room.setMicMuted(!micOff) }) { Text(if (micOff) "Unmute" else "Mute") }
                OutlinedButton(onClick = { m.room.setCameraMuted(!cameraOff) }) { Text(if (cameraOff) "Camera on" else "Camera off") }
                OutlinedButton(onClick = m::flipCamera) { Text("Flip") }
            }
            if (m.mine != null) Button(enabled = !m.busy, onClick = {
                m.shareWatchLink { link ->
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                    context.startActivity(Intent.createChooser(send, "Share a watch link for one person"))
                }
            }) { Text("Invite a viewer") }
            OutlinedButton(onClick = m::leave) { Text("Leave") }
        }
    }
}

/** Shows one video track, and lets go of it when it leaves the screen. */
@Composable
private fun Video(track: VideoTrack, mirror: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val view = remember {
        SurfaceViewRenderer(context).apply {
            init(PFStreamKitRoom.eglBase.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        }
    }
    DisposableEffect(track) {
        track.addSink(view)
        onDispose { runCatching { track.removeSink(view) } } // the track is already gone after a disconnect
    }
    DisposableEffect(Unit) { onDispose { view.release() } }
    // The view takes the shape of the video, so the whole picture shows. A view of a fixed size would crop it.
    Box(modifier.fillMaxWidth(), Alignment.Center) {
        AndroidView({ view }, Modifier.wrapContentSize().clip(RoundedCornerShape(8.dp)), update = { it.setMirror(mirror) })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowButtons(content: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) { content() }

@Composable
private fun Heading(text: String) = Text(text, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)

@Composable
private fun Action(label: String, busy: Boolean, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 54.dp), enabled = !busy) { Text(label, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }

@Composable
private fun Field(value: String, onChange: (String) -> Unit, label: String, type: KeyboardType) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
    visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None
)
