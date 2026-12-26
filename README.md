# Pubfuse Stream Kit for Android

Live video and audio rooms for Android apps, on [Pubfuse Stream Kit](https://streamkit.pubfuse.com). Android 7 (API 24) or later.

## Install

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.andretodman:streamkit-android:1.0.0")
}
```

## Use

Your server asks Stream Kit for a token ([how](https://streamkit.pubfuse.com/docs)) and sends its `url` and `token` to the app. Never put your Stream Kit key or secret in the app.

Ask for `CAMERA` and `RECORD_AUDIO` at runtime before publishing. Call the room from the main thread.

```kotlin
import com.pubfuse.streamkit.PFStreamKitRoom
import kotlinx.coroutines.flow.first
import livekit.org.webrtc.SurfaceViewRenderer

val room = PFStreamKitRoom(context)

lifecycleScope.launch {
    room.connect(serverUrl = url, token = token)
    val state = room.state.first { it != "connecting" }
    if (state == "connected") room.enableCameraAndMicrophone() // publishers only
}

// Show video in a SurfaceViewRenderer from your layout
renderer.init(PFStreamKitRoom.eglBase.eglBaseContext, null)
lifecycleScope.launch {
    room.localVideo.collect { track -> track?.addSink(renderer) }
}
// Other people's video: collect room.remoteVideos and add a sink to each it.track
```

When you are done, call `room.disconnect()` and `renderer.release()`.

- Controls: `setMicMuted()`, `setCameraMuted()`, `switchCamera()`, `stopPublishing()`, `sendData()`
- Watch: `state`, `participants`, `remoteVideos`, `activeSpeakers`, `connectionQuality`, `canPublish`, `lastError`, `dataReceived`
- Support: `diagnostics()` returns the connection details as JSON

If the connection drops, `state` becomes `disconnected` and `closedByUser` is false. Call `connect` again to come back.

## License

MIT. Video runs on [WebRTC](https://github.com/webrtc-sdk/android), which has its own license.
