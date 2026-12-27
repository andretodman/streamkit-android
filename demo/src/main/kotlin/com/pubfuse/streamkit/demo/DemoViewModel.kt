package com.pubfuse.streamkit.demo

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pubfuse.streamkit.PFStreamKitRoom
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class DemoViewModel(app: Application) : AndroidViewModel(app) {
    private val account = DemoAccount(app)
    val room = PFStreamKitRoom(app)

    var signedIn by mutableStateOf(account.signedIn); private set
    var busy by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null)
    var needsProject by mutableStateOf(false); private set
    var recorded by mutableStateOf(false); private set
    /** A link that was opened or pasted. The person confirms it before the app joins. */
    var invitation by mutableStateOf<RoomLink?>(null); private set
    /** The room we are in, or null on the start page. */
    var joined by mutableStateOf<RoomLink?>(null); private set
    /** Set when we opened the room ourselves, so we can make watch links. */
    var mine by mutableStateOf<DemoAccount.Room?>(null); private set
    /** Our own picture is mirrored only when it comes from the front camera. */
    var frontCamera by mutableStateOf(true); private set
    private var recordingCheck: Job? = null

    fun signIn(email: String, password: String) = work { account.signIn(email, password); signedIn = true }
    fun signOut() { account.signOut(); signedIn = false; needsProject = false }
    fun createProject() = work { account.createProject(); needsProject = false }

    fun openLink(text: String) {
        message = null
        invitation = RoomLink.parse(text)
        if (invitation == null) message = "That isn't a complete Stream Kit room link. Ask for a new one."
    }
    fun forgetLink() { invitation = null }

    /** Call this after the camera and microphone are allowed. */
    fun goLive() = work {
        try {
            val opened = account.startRoom()
            join(opened.host)
            mine = opened
        } catch (e: DemoAccount.NoProject) {
            needsProject = true
        }
    }
    fun acceptLink() = work { invitation?.let { join(it) }; invitation = null }

    /** This is all it takes to join with the Stream Kit SDK. */
    private suspend fun join(link: RoomLink) {
        room.connect(serverUrl = link.url, token = link.token)
        val state = withTimeoutOrNull(15_000) { room.state.first { it != "connecting" } }
        if (state != "connected") {
            val reason = room.lastError.value
            room.disconnect()
            throw IllegalStateException(reason ?: "Could not reach the room. Check your connection and try again.")
        }
        if (link.canPublish) room.enableCameraAndMicrophone()
        frontCamera = true
        joined = link
        recordingCheck = viewModelScope.launch {
            while (true) {
                runCatching { recorded = account.isRecorded(link.token) }
                delay(10_000)
            }
        }
    }

    fun leave() {
        recordingCheck?.cancel()
        room.disconnect()
        joined = null
        mine = null
        recorded = false
    }

    fun flipCamera() { room.switchCamera(); frontCamera = !frontCamera }

    fun shareWatchLink(share: (String) -> Unit) = work { mine?.let { share(account.watchLink(it)) } }

    private fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        viewModelScope.launch {
            try { block() } catch (e: Exception) {
                message = e.message ?: "Something went wrong. Try again."
                signedIn = account.signedIn
            } finally { busy = false }
        }
    }

    override fun onCleared() = room.disconnect()
}
