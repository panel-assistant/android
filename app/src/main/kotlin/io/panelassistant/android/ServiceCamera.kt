package io.panelassistant.android

import android.content.Context
import android.hardware.camera2.CameraManager
import android.util.Log
import io.panelassistant.android.camera.CameraCapabilityReason
import io.panelassistant.android.camera.cameraCapabilityReason
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.util.ServiceRuntimeOwner
import io.panelassistant.android.util.SuccessStickyProbe

/**
 * Whether this panel offers a camera at all. [declared] is the profile's tri-state `hardware.camera`
 * and [observed] is what enumerating Android's cameras found, or null while that probe has not answered.
 *
 * The direction is deliberately the opposite of [zigbeeCapabilityPresent]. A zigbee gateway lives at a
 * profile-supplied path that nothing can discover, so there an observation may only veto a declaration.
 * A camera is enumerated by `CameraManager`, which is Android's authoritative and universal answer, so
 * here an observation may grant one: a board whose profile says nothing still offers the camera Android
 * can see, instead of every owner of camera hardware having to author a profile first.
 *
 * A declaration still wins in both directions. The two boards that declare a camera are unaffected by a
 * probe that throws, and a board whose enumerated device is not a usable room camera is suppressed with
 * an explicit `camera: false`.
 *
 * The boolean is derived from [cameraCapabilityReason] rather than restated here, because the panel now
 * has to explain the answer as well as act on it, and a capability that disagreed with its own stated
 * reason would be the worst of both.
 */
internal fun cameraCapabilityPresent(declared: Boolean?, observed: Boolean?): Boolean =
    cameraCapabilityReason(declared, observed).capable

/**
 * The room camera: whether this panel has one and why, its one session owner, and the RTSP stream.
 *
 * The service calls each hook at the point in its own build, start and teardown sequence where this
 * code ran before it moved here. Every constructor lookup is read when used, never captured: the
 * service creates this owner before any of them exists.
 */
internal class ServiceCamera(
    private val service: Context,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val displayPower: () -> ServiceDisplay,
    private val controls: () -> ServiceSystemControls,
    private val voiceAudio: () -> ServiceVoiceAudio,
) {
    lateinit var session: io.panelassistant.android.camera.CameraSessionOwner
        private set
    // The RTSP transport for the camera trial. It listens only while the camera switch is on, holds no
    // thread until then, and is drained before the camera owner so no client can reattach mid-stop.
    private lateinit var stream: io.panelassistant.android.camera.CameraRtspServer
    // The same server on a panel without a camera, where only sound goes out. The two share a port and never
    // both listen: the camera's needs a camera, this one the settled answer that there is none.
    private lateinit var soundStream: io.panelassistant.android.camera.CameraRtspServer

    /**
     * What a panel without a camera sends. A conversation that a press at this panel opened leases the
     * microphone itself and hands its frames here; until one does, listeners hear silence.
     */
    val sound = io.panelassistant.android.camera.PanelSound(::elapsedUs)

    /**
     * Whether Android enumerates any camera on this board.
     *
     * Sticky in BOTH directions, unlike the zigbee probe: camera hardware does not appear or vanish at
     * runtime, so an empty list is a definitive answer rather than a failed probe. Only a throw is
     * retried, which is the camera service not yet being up early in boot. That keeps the privacy
     * contract's "idle cost is zero" promise — a panel without a camera enumerates once, not forever.
     *
     * The acceptance rule is exactly the one the session's own `chooseCamera` applies: any enumerated
     * camera counts, because that function prefers a front-facing lens but never filters on it. So the
     * panel cannot offer a camera that the session would then refuse to open as `no_camera_id`.
     */
    private val presence = SuccessStickyProbe(
        probe = { service.getSystemService(CameraManager::class.java)?.cameraIdList?.isNotEmpty() },
        initialBackoffMs = 5_000L,
        maxBackoffMs = 300_000L,
    )

    /**
     * Why this panel does or does not offer a camera, from the same two inputs as the capability. This is
     * the only place either input is read, so the answer the panel acts on and the answer it shows a user
     * are the same answer.
     */
    fun reason(resolved: DeviceProfile = profile()): CameraCapabilityReason =
        cameraCapabilityReason(resolved.cameraDeclared, presence.get())

    /** The settled answer; null while Android has not enumerated its cameras yet. */
    fun settledPresence(): Boolean? = reason().takeUnless { it == CameraCapabilityReason.UNDETERMINED }?.capable

    /**
     * Whether this panel serves sound without a picture: it can play a caller, and Android has answered that it
     * has no camera. Null while Android has not. Asked as Panel Assistant is told what the panel has, and the
     * port opens with the first yes, so a panel no Panel Assistant has reached never opens it.
     */
    fun offerSound(): Boolean? = settledPresence()?.let { camera ->
        (!camera && profile().hasSpeaker).also { if (it) soundStream.setListening(true) }
    }

    private fun elapsedUs() = android.os.SystemClock.elapsedRealtimeNanos() / 1_000L

    /**
     * Camera trial. Built beside the LED it borrows for off-screen indication and the screen whose
     * intended-off state decides the handover; nothing runs until a subscriber asks for a frame.
     * The stream transport reads the session through the FIELD so construction order does not matter:
     * it only asks for the camera once a client connects, which cannot happen before the session
     * exists because the session is what turns listening on.
     */
    fun build() {
        val talkBack = voiceAudio().talkBack.takeIf { profile().hasSpeaker }
        soundStream = io.panelassistant.android.camera.CameraRtspServer(
            source = { io.panelassistant.android.camera.NoPicture },
            log = { Log.w(TAG, "panel sound: $it") },
            clockUs = ::elapsedUs,
            audio = sound,
            talkBack = talkBack,
        )
        stream = io.panelassistant.android.camera.CameraRtspServer(
            source = { session },
            log = { Log.w(TAG, "camera stream: $it") },
            clockUs = ::elapsedUs,
            talkBack = talkBack,
            audio = io.panelassistant.android.camera.AndroidCameraAudioSource(
                source = { voiceAudio().sharedMicrophone.get() },
                admitted = {
                    // Any offered microphone: an unproven silent one costs only a silent track.
                    voiceAudio().microphonePresence().offered && config().cameraEnabled && !teardownBoundary.isStopping &&
                        androidx.core.content.ContextCompat.checkSelfPermission(service, android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                },
                foreground = { active -> voiceAudio().microphoneClaims.set("camera", active) },
                log = { message, error -> Log.w(TAG, message, error) },
            ),
        )
        session = io.panelassistant.android.camera.CameraSessionOwner(
            context = service,
            hasCamera = { reason().capable },
            capabilityReason = { reason() },
            enabled = { config().cameraEnabled },
            defaultResolution = { config().cameraResolution },
            defaultFps = { config().cameraFps },
            defaultKbps = { config().cameraKbps },
            exposureEv = { config().cameraExposureEv },
            transport = stream,
            permissionGranted = {
                androidx.core.content.ContextCompat.checkSelfPermission(service, android.Manifest.permission.CAMERA) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            },
            indicator = io.panelassistant.android.camera.CameraIndicator(
                context = service,
                ledEffect = controls().ledEffect,
                // Re-derive from persisted intent through whichever runtime is current, never a snapshot.
                restoreLed = { runCatching { runtime().current().core.reapplyStoredLed() } },
                screenOff = { displayPower().screen.isIntendedOff() },
                cameraLensOffsetPx = profile().cameraLensOffsetPx,
            ),
            foreground = io.panelassistant.android.camera.AndroidCameraForegroundGate(service),
        )
    }

    /** Dashboard pages ask this service's camera owner from here until [closeAdmission]. */
    fun admitPages() {
        io.panelassistant.android.camera.PageCameraAdmission.source = session
    }

    fun installPermissionPrompt() {
        io.panelassistant.android.camera.CameraPermissionPrompt.install(
            object : io.panelassistant.android.camera.CameraPermissionPrompt.Store {
                override var declined: Boolean
                    get() = config().cameraPermissionDeclined
                    set(value) { config().cameraPermissionDeclined = value }
            },
        )
    }

    fun onEnabledChanged() {
        if (::session.isInitialized) session.onEnabledChanged()
    }

    fun onExposureChanged() {
        if (::session.isInitialized) session.onExposureChanged()
    }

    fun closeAdmission() {
        io.panelassistant.android.camera.PageCameraAdmission.source = null
        if (::session.isInitialized) session.closeAdmission()
    }

    /**
     * The stream transport before the camera: every client is disconnected and its lease returned before
     * [closeSession] tears the session down, and no new client can reattach.
     */
    fun closeStream(closeOwner: (String, () -> Unit) -> Unit) {
        if (::stream.isInitialized) closeOwner("camera stream") { stream.stop() }
        if (::soundStream.isInitialized) closeOwner("panel sound") { soundStream.stop() }
    }

    fun closeSession(closeOwnerResult: (String, () -> Boolean) -> Unit) {
        if (::session.isInitialized) {
            closeOwnerResult("camera") {
                runCatching { session.stop().get(CAMERA_STOP_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.isSuccess
            }
        }
    }

    private companion object {
        const val TAG = PaneldService.TAG
        const val CAMERA_STOP_MS = 3_000L
    }
}
