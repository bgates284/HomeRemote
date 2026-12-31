package app.homeremote.ui

import android.Manifest
import android.app.Activity
import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Doorbell
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.homeremote.Call
import app.homeremote.HomeActions
import app.homeremote.RingState
import app.homeremote.ring.VideoFeed
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import app.homeremote.ring.Doorbell as Bell

@Composable
fun DoorbellCard(bell: Bell, actions: HomeActions) {
    val ready = bell.online && !bell.liveOff
    HomeCard {
        Row(
            Modifier.fillMaxWidth().clickable(ready, onClickLabel = "Live view") { actions.openDoorbell(bell) }.padding(16.dp, 12.dp),
            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
        ) {
            Badge(Icons.Rounded.Doorbell, if (ready) Sound else null)
            Title(
                bell.name,
                listOfNotNull(
                    if (!bell.online) "Offline" else if (bell.liveOff) "Live view is turned off in the Ring app" else "Tap for live view",
                    bell.battery?.let { "Battery $it%" },
                ).joinToString(" · "),
                Modifier.weight(1f),
            )
        }
    }
}

/** Live view, over the whole screen. [video] draws the picture. */
@Composable
fun DoorbellScreen(call: Call, actions: HomeActions, video: @Composable (Modifier) -> Unit) {
    var refused by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        refused = !it
        if (it) actions.talk(true)
    }
    BackHandler(onBack = actions::closeDoorbell)
    val view = LocalView.current
    val activity: Activity? = LocalActivity.current
    DisposableEffect(Unit) {
        val stream = activity?.volumeControlStream
        view.keepScreenOn = true
        activity?.volumeControlStream = AudioManager.STREAM_VOICE_CALL
        onDispose {
            view.keepScreenOn = false
            stream?.let { activity.volumeControlStream = it }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (call.problem == null) video(Modifier.align(Alignment.Center).wrapContentSize())
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), Arrangement.SpaceBetween, Alignment.CenterHorizontally) {
            Text(call.bell.name, style = MaterialTheme.typography.titleLarge, color = Color.White)
            when {
                call.problem != null -> Text(call.problem, color = Color.White)
                !call.live -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(strokeWidth = 2.dp)
                    Text("Connecting to the doorbell…", color = Color.White)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (call.talking) Text("They can hear you", color = Lamp)
                else if (refused) Text("To talk, allow Home Remote to use the microphone in the phone's settings.", color = Lamp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (call.problem != null) Button({ actions.openDoorbell(call.bell) }) { Text("Try again") }
                    else Button(
                        { if (call.talking) actions.talk(false) else ask.launch(Manifest.permission.RECORD_AUDIO) },
                        enabled = call.live,
                        colors = if (call.talking) ButtonDefaults.buttonColors(Lamp, Color(0xFF3A2A0C)) else ButtonDefaults.buttonColors(),
                    ) {
                        Icon(if (call.talking) Icons.Rounded.MicOff else Icons.Rounded.Mic, null, Modifier.padding(end = 8.dp))
                        Text(if (call.talking) "Stop talking" else "Talk")
                    }
                    TextButton(actions::closeDoorbell) { Text("Close", color = Color.White) }
                }
            }
        }
    }
}

@Composable
fun DoorbellVideo(feed: VideoFeed, modifier: Modifier) = AndroidView(
    factory = { context ->
        SurfaceViewRenderer(context).apply {
            init(feed.egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            feed.view = this
        }
    },
    modifier = modifier,
    onRelease = {
        if (feed.view === it) feed.view = null
        it.release()
    },
)

@Composable
fun RingSetup(state: RingState, actions: HomeActions, padding: PaddingValues) {
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val idle = !state.busy
    Column(
        Modifier.padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp, 4.dp, 16.dp, 24.dp),
        Arrangement.spacedBy(10.dp),
    ) {
        if (state.signedIn) {
            Part("This phone is signed in to Ring.") { TextButton(actions::signOutRing) { Text("Sign out of Ring") } }
            return@Column
        }
        Part(
            "For live video and talking through your doorbell. No Ring subscription is needed.\n\nYour password goes only to Ring and isn't saved. " +
                "Ring doesn't support other apps using it this way, so it may stop working one day. Keep the Ring app for alerts when someone rings.",
        ) {
            Field("Ring email", email, KeyboardType.Email) { email = it }
            Field("Ring password", password, KeyboardType.Password) { password = it }
            state.codeHint?.let {
                Text(it)
                Field("Code", code, KeyboardType.Number) { code = it }
            }
            state.problem?.let { Text(it, color = Lamp) }
            Button(
                { actions.signInRing(email.trim(), password, code.trim()) },
                enabled = idle && "@" in email && password.isNotEmpty() && (state.codeHint == null || code.isNotBlank()),
            ) { Text(if (idle) "Sign in" else "Signing in…") }
        }
    }
}
