package io.panelassistant.android

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.util.Log
import io.panelassistant.android.assist.PanelBroadcast
import io.panelassistant.android.assist.PressedMicrophone
import io.panelassistant.android.assist.SoundLink
import io.panelassistant.android.assist.SoundLinkPage
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.http.ServerAudioInputs
import io.panelassistant.android.media.AudioPlaybackCoordinator
import io.panelassistant.android.media.NotificationAudioPolicy
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.ServiceRuntimeOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The service's voice, microphone, audio playback and media player: the Panel Assistant voice channel,
 * the voice-assistant coordinator, the one shared microphone and its foreground claims and mute watch,
 * the announcement lane and the media player Home Assistant drives.
 *
 * The service calls each hook at the point in its own build, start and teardown sequence where this
 * code ran before it moved here. [config], [profile], [standingDown], [silentBootChime], [runtime],
 * [volume] and [mainHandler] are read when used, never captured: the service creates this owner
 * before any of them exists.
 */
internal class ServiceVoiceAudio(
    private val service: Context,
    private val scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val notifications: ServiceNotifications,
    private val config: () -> Config,
    private val profile: () -> DeviceProfile,
    private val standingDown: () -> Boolean,
    private val silentBootChime: () -> Boolean,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val volume: () -> io.panelassistant.android.control.VolumeController,
    private val mainHandler: () -> android.os.Handler,
    private val reconfigure: (Set<String>) -> Unit,
    /** What the panel sends without a picture, for a call answered here. */
    private val ownSound: () -> io.panelassistant.android.audio.PcmConsumer,
) {
    // Voice-assistant phase authority, driven by the coordinator. Home Assistant sees the phase as its
    // satellite entity's state; on the panel it drives the listening indicator.
    private val voiceStateAuthority = io.panelassistant.android.assist.VoiceStateAuthority()
    // The panel's side of its Assist satellite, carried on the Panel Assistant session.
    lateinit var panelAssistantVoice: io.panelassistant.android.panelassistant.PanelAssistantVoice
        private set
    val wakeWordCatalog by lazy { io.panelassistant.android.assist.wakeword.WakeWordCatalog(service) }
    lateinit var audio: AudioPlaybackCoordinator
        private set
    /** Panel Assistant's synchronised voice stream, offered whenever the library loads. */
    val voiceStream by lazy {
        io.panelassistant.android.panelassistant.PanelAssistantVoiceStream(
            io.panelassistant.android.media.VoiceStreamPlayer.forService(service, BuildConfig.VERSION_NAME) {
                streamLevel(AudioManager.STREAM_MUSIC) > 0 && io.panelassistant.android.audio.SpeechGain.forStream() > 0
            },
            requireAcceptance = true,
            onBroadcast = io.panelassistant.android.assist.VoiceAttention::broadcast,
            log = { Log.i(TAG, it) },
        )
    }
    /** Wake clips waiting for Panel Assistant (protocol section 29), kept outside every backup. */
    val wakeClips by lazy {
        io.panelassistant.android.assist.WakeClips(
            java.io.File(service.noBackupFilesDir, "wake-clips"),
            until = { config().voiceWakeClipsUntil },
            versionCode = BuildConfig.VERSION_CODE,
            storagePressure = {
                io.panelassistant.android.storage.StorageHealthRuntime.snapshot().pressureSeverity.let {
                    it == io.panelassistant.android.storage.StorageHealthSeverity.WARNING ||
                        it == io.panelassistant.android.storage.StorageHealthSeverity.CRITICAL
                }
            },
            microphone = { microphonePresence().offered },
            configuredOwner = { io.panelassistant.android.HaConnectionRoutes.ownerKey(config()) },
            endConsent = { unclaimed -> config().endWakeClipConsent(unclaimed) },
        )
    }
    lateinit var media: io.panelassistant.android.media.PanelMediaPlayer
        private set
    lateinit var voice: io.panelassistant.android.assist.VoiceAssistantCoordinator
        private set
    lateinit var sharedMicrophone: io.panelassistant.android.assist.ConfiguredMicrophoneSource
        private set
    lateinit var roomNoise: io.panelassistant.android.audio.RoomNoiseMonitor
        private set
    // The panel's own sounds, which the room noise reading leaves out. Replies and notification sounds
    // also gate wake-word capture on panels without armed platform AEC; music from the media player
    // does not, so the wake word works over it.
    private val playbackActivity = io.panelassistant.android.audio.PlaybackActivity(
        recent = { io.panelassistant.android.assist.VoiceAttention.chime },
        listenedOver = setOf("media"),
    )
    // Any change of the panel volume is the owner's or Home Assistant's: adaptive volume never sets it.
    private val volumeChangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
            if (intent.action == STREAM_MUTE_CHANGED_ACTION) {
                runCatching { runtime().current().core.mediaChanged() }
                return
            }
            // Android also announces a volume set to its current value; only a real change holds.
            val value = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
            val previous = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
            if (value >= 0 && value == previous) return
            if (::roomNoise.isInitialized) roomNoise.onManualVolumeChange()
        }
    }
    /**
     * What the other end of a conversation says, as this panel plays it. Whoever plays it opens a track here for
     * the whole conversation, and the shared microphone takes that voice back out of what it sends.
     */
    val caller = io.panelassistant.android.audio.EchoReference()

    /** A caller's voice, as the camera's stream brings it. */
    val talkBack = io.panelassistant.android.media.TalkBackSpeaker(
        caller = caller,
        onSounding = { on ->
            playbackActivity.set("talk_back", on)
            media.hold(io.panelassistant.android.media.PanelMediaPlayer.Hold.TALK_BACK, on)
        },
        log = { Log.w(TAG, it) },
    )
    val microphoneClaims = io.panelassistant.android.audio.MicrophoneForegroundClaims(::updateMicrophoneForeground)
    val microphoneMute = io.panelassistant.android.audio.MicrophoneMuteWatch(
        service, { microphonePresence().offered },
        { muted, initial ->
            if (muted) closeToOthers()
            io.panelassistant.android.assist.publishMicrophoneMute { voice }(muted, initial)
            if (::roomNoise.isInitialized) scope.launch { roomNoise.refresh() }
        }, portalPrivacy = { profile().id == "meta-portal-10-gen2" },
        ownerMuted = { config().microphoneMute })
    // One coalesced restart per burst of voice_* changes: a bundle import writes every key in turn and
    // must not rearm the listener once per key.
    @Volatile private var voiceRestart: kotlinx.coroutines.Job? = null
    private val voicePrefsListener = serviceConfigurationListener(
        reconfigure, wakeClipsChanged = { wakeClips.consentChanged() }, microphoneMuteChanged = ::microphoneMuteChanged,
    ) {
        voiceRestart?.cancel()
        voiceRestart = scope.launch {
            kotlinx.coroutines.delay(VOICE_SETTINGS_COALESCE_MS)
            restartListening()
            panelAssistantVoice.configurationChanged()
            io.panelassistant.android.assist.DashboardAssist.changed()
        }
    }

    /**
     * The one reconfiguration path for the panel's own listening, after a voice setting changes and after a
     * stale source is freed: room noise shares the wake word's capture, so it lets go first and both are taken
     * again on the source the current route builds.
     */
    private fun restartListening() {
        if (::roomNoise.isInitialized) roomNoise.release()
        voice.start()
        if (::roomNoise.isInitialized) roomNoise.refresh()
    }

    /** Re-read the room noise and adaptive-volume settings; called after a setting changes. */
    fun roomNoiseChanged() {
        if (::roomNoise.isInitialized) scope.launch { roomNoise.refresh() }
    }
    /**
     * What this panel tells Home Assistant it hears, or null when it has no microphone to be a satellite
     * with. Read from the panel's own settings and model catalogue, which stay the one store.
     */
    private fun voiceConfiguration(): io.panelassistant.android.panelassistant.PanelAssistantVoiceConfiguration? =
        io.panelassistant.android.panelassistant.PanelAssistantVoiceConfiguration.of(
            config(),
            if (::voice.isInitialized) voice.microphoneStatus()
            else io.panelassistant.android.audio.MicrophoneStatus(microphonePresence()),
            wakeWordCatalog,
        )
    /** The shared microphone's capture route for status surfaces; reads the built source only, never opens one. */
    fun captureRoute(): io.panelassistant.android.audio.CaptureRouteReport? =
        if (::sharedMicrophone.isInitialized) sharedMicrophone.captureRoute() else null

    /** The one place the profile's microphone declaration meets Android's report. */
    fun microphonePresence(of: DeviceProfile = profile()) =
        io.panelassistant.android.audio.MicrophonePresence.of(of.microphoneDeclared, service)

    private fun mayRecord() =
        androidx.core.content.ContextCompat.checkSelfPermission(service, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** The setting itself as well as the watch's reading, so a restart while muted never arms first. */
    private fun microphoneMuted() = config().microphoneMute || microphoneMute.mute.muted

    /**
     * Add or drop the microphone foreground-service type around a microphone lease.
     *
     * Call it on the main thread with `true` as the first lease opens and `false` as the last one is
     * released; it is idempotent and inert until something actually calls it. Returns whether the
     * type is now what was asked for, so a caller that needs the microphone can refuse to start
     * capture it is not allowed to run. Before Android 11 there is no microphone type to claim and
     * no while-in-use restriction to satisfy, so it succeeds without claiming anything.
     *
     * **Android 14 will refuse a microphone foreground service that is started from the background.**
     * A `while-in-use` type may only be claimed from a state that allows it — an activity in the
     * foreground, or one of the documented exemptions — and a claim made from the background throws
     * `ForegroundServiceStartNotAllowedException` (or, on some builds, silently omits the type).
     * That is a policy question about *when* capture may begin, and it belongs to whatever owns the
     * leases, not here: this method reports the failure and leaves the service running with the
     * types it already had.
     */
    internal fun setMicrophoneForegroundActive(active: Boolean): Boolean = microphoneClaims.set("voice", active)

    private fun updateMicrophoneForeground(active: Boolean): Boolean {
        if (standingDown() || teardownBoundary.isStopping) return false
        return notifications.updateMicrophoneForeground(
            active,
            silent = silentBootChime(),
        )
    }

    /** The voice channel Panel Assistant carries; built before the Home Assistant links that carry it. */
    fun buildAnnouncements() {
        panelAssistantVoice = io.panelassistant.android.panelassistant.PanelAssistantVoice(
            scope = scope,
            configuration = ::voiceConfiguration,
            onAnnouncement = { announcement ->
                val done = { stopped: Boolean -> panelAssistantVoice.played(announcement.announceId, stopped) }
                if (::voice.isInitialized) {
                    voice.announce(
                        io.panelassistant.android.assist.VoiceAnnouncement(
                            announcement.url, announcement.preannounceUrl, announcement.listenAfter,
                            stream = announcement.stream, text = announcement.message, done = done,
                        ),
                    )
                } else {
                    done(false)
                }
            },
            log = { message -> Log.i(TAG, message) },
            onColors = { colors -> io.panelassistant.android.assist.VoiceAttention.colors = colors },
            onTimers = io.panelassistant.android.assist.VoiceAttention.timers::set,
            acceptVoiceStream = { voiceStream.accept(it) },
        )
    }

    /** The one microphone source voice and the camera stream share. */
    fun buildSharedMicrophone() {
        sharedMicrophone = io.panelassistant.android.assist.ConfiguredMicrophoneSource(
            route = {
                io.panelassistant.android.assist.ConfiguredMicrophoneSource.routeFor(config(), profile().microphoneCapture)
            },
            buildRoute = { route ->
                io.panelassistant.android.audio.AndroidMicrophoneSource(service.applicationContext, route, held = { config().microphoneMute }, caller = caller)
                    .also(io.panelassistant.android.audio.MicrophoneAdmission::observe)
            },
            scope = scope,
            onFree = { if (::voice.isInitialized && !teardownBoundary.isStopping) restartListening() },
        )
    }

    /** The volume of [stream], 0..1; 0 while it is muted. */
    private fun streamLevel(stream: Int): Double {
        val audioManager = service.getSystemService(AudioManager::class.java)
        if (audioManager == null || audioManager.isStreamMute(stream)) return 0.0
        val max = audioManager.getStreamMaxVolume(stream)
        return if (max > 0) audioManager.getStreamVolume(stream).toDouble() / max else 0.0
    }

    /** The media player, the announcement lane and the voice-assistant coordinator. */
    fun buildPlayback() {
        // Home Assistant's media player. Announcements (speech, with the silent tail that keeps the last
        // syllable) go to the announcement lane below; other media streams here.
        media = io.panelassistant.android.media.PanelMediaPlayer(
            streams = AudioPlayer.mediaStreams(service.cacheDir, scope) { block -> mainHandler().post(block) },
            post = { block -> mainHandler().post(block) },
            announce = { url, stream ->
                if (stream != null && ::voice.isInitialized) voice.announceStreamedMedia(url, stream) else (if (stream != null) audio.submitStreamForGeneration(stream) else audio.submitForGeneration(url, speech = true)) != null
            },
            cancelAnnouncement = { audio.stopAnnouncements() },
            ownerStopped = { if (::voice.isInitialized) voice.ownerStopped() },
            muted = volume()::isMuted,
            setMuted = volume()::setMuted,
            log = { Log.w(TAG, it) },
        )
        media.setChangeListener {
            playbackActivity.set("media", media.sounding)
            runCatching { runtime().current().core.mediaChanged() }
        }
        val notificationManager = service.getSystemService(NotificationManager::class.java)
        val notificationAudioPolicy = NotificationAudioPolicy(
            interruptionAllowed = {
                notificationManager?.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL
            },
            mediaVolume = { streamLevel(AudioManager.STREAM_MUSIC) },
            alarmVolume = { streamLevel(AudioManager.STREAM_ALARM) },
        )
        audio = AudioPlaybackCoordinator(
            AudioPlayer.factory(service.cacheDir, voiceStream),
            onFailure = { error -> Log.w(TAG, "audio playback failed: ${error.javaClass.simpleName}") },
            onBusyChanged = { busy ->
                playbackActivity.set("announcement", busy)
                media.hold(io.panelassistant.android.media.PanelMediaPlayer.Hold.ANNOUNCEMENT, busy)
            },
            notificationRoute = { critical -> runCatching { notificationAudioPolicy.route(critical) }.getOrNull() },
            alarmPlaybackAllowed = { runCatching { notificationAudioPolicy.alarmPlaybackAllowed() }.getOrDefault(false) },
        )
        // Arms when the setting is on and the panel has a microphone; an unproven one (Android's report
        // alone, which some boards make for silent hardware) is checked by the coordinator first.
        voice = io.panelassistant.android.assist.voiceAssistantCoordinator(
            context = service,
            config = config(),
            scope = scope,
            audio = audio,
            microphone = { microphonePresence() },
            onMicrophoneStatus = {
                panelAssistantVoice.configurationChanged()
                // The check's verdict decides whether the dashboard's Assist button comes to the panel.
                io.panelassistant.android.assist.DashboardAssist.changed()
            },
            muted = ::microphoneMuted,
            ownerMuted = { config().microphoneMute },
            source = { sharedMicrophone.get() },
            foregroundMicrophone = ::setMicrophoneForegroundActive,
            state = voiceStateAuthority,
            engineFactory = io.panelassistant.android.assist.MicroWakeWordEngineFactory(
                wakeWordCatalog::load,
                log = { Log.i(TAG, it) },
                sensitivity = { config().voiceSensitivity },
                speechModel = { io.panelassistant.android.assist.wakeword.SpeechModel.load(service) },
                speechHolds = { config().voiceRequireSpeech },
            ),
            voice = panelAssistantVoice,
            log = { Log.i(TAG, it) },
            wakeClips = wakeClips,
            platformAecArmed = { captureRoute()?.active?.aec == io.panelassistant.android.audio.AecState.ARMED },
            playbackActive = playbackActivity::gatesWake,
        )
        roomNoise = io.panelassistant.android.audio.RoomNoiseMonitor(
            enabled = { config().roomNoiseSensor },
            admitted = {
                // Until the mute has been read once, "not muted" is only a default: wait for the reading.
                microphonePresence().offered && microphoneMute.mute.knownUnmuted &&
                    !teardownBoundary.isStopping && mayRecord()
            },
            source = { runCatching { sharedMicrophone.get() }.getOrNull() },
            foreground = { active -> microphoneClaims.set("noise", active) },
            publish = { level -> runCatching { runtime().current().core.publishRoomNoise(level) } },
            playedSince = playbackActivity::playedSince,
            adaptiveEnabled = { config().adaptiveVolume && config().roomNoiseSensor },
            quietPercent = { config().adaptiveVolumeQuietPercent },
            log = { Log.i(TAG, it) },
        )
        io.panelassistant.android.audio.SpeechGain.current = roomNoise::speechGain
        // A dashboard page may record when the owner's setting allows it and the panel has a microphone;
        // the wake word and room noise step aside while it does.
        val ownListening = object : io.panelassistant.android.audio.PageCaptureYield {
            override fun yieldToPage(): Boolean = voice.yieldToPage().also { if (it) roomNoise.yieldToPage() }
            override fun resumeAfterPage() {
                voice.resumeAfterPage()
                roomNoise.resumeAfterPage()
            }
        }
        io.panelassistant.android.audio.MicrophoneAdmission.yieldToPagesWith(ownListening)
        io.panelassistant.android.audio.MicrophoneAdmission.allowWebViewCaptureWhen {
            config().dashboardMicrophone && microphonePresence().offered
        }
        val usable = {
            io.panelassistant.android.assist.DashboardAssist.takesButton(true, voice.microphoneStatus()) && mayRecord()
        }
        // Opened by a press at this panel, for a broadcast or a conversation; each claims the microphone in its own name.
        val pressed = { claim: String ->
            PressedMicrophone(
                muted = ::microphoneMuted,
                usable = usable,
                source = { sharedMicrophone.get() },
                foreground = { active -> microphoneClaims.set(claim, active) },
                pauseListening = { voice.yieldToBroadcast().also { if (it) roomNoise.yieldToPage() } },
                resumeListening = ownListening::resumeAfterPage,
                micGainDb = { config().voiceMicGainDb },
            )
        }
        PanelBroadcast.current = PanelBroadcast(
            scope = scope,
            voice = panelAssistantVoice,
            microphone = pressed("broadcast"),
        )
        SoundLink.current = SoundLink(
            scope = scope,
            microphone = pressed("conversation"),
            openPage = { heard -> SoundLinkPage(service, heard) },
            connect = { io.panelassistant.android.assist.AssistPipelineClient(config()).socket() },
            speaker = talkBack,
            ownSound = ownSound(),
            address = { io.panelassistant.android.util.localIpv4() },
            carries = { SoundLinkPage.NEEDS.all { webViewFeatureSupported(it) } },
            appTapping = { io.panelassistant.android.control.InteractiveController.tapping },
            silence = voice::stopAssist,
            log = { Log.i(TAG, it) },
        )
        // The dashboard's own Assist button starts a turn here wherever the panel can listen at all.
        io.panelassistant.android.assist.DashboardAssist.serveWith(
            whenOffered = { io.panelassistant.android.assist.DashboardAssist.takesButton(config().voiceEnabled, voice.microphoneStatus()) },
            hasMicrophone = { microphonePresence().offered },
            start = object : io.panelassistant.android.assist.DashboardAssist.Starter {
                override fun start(pipelineId: String?) = voice.triggerDashboardAssist(pipelineId)
                // Off the main thread: the coordinator can be loading a wake-word model under its lock.
                override fun end() {
                    val stop = voice.endTurn()
                    scope.launch { stop() }
                }
            },
        )
        io.panelassistant.android.assist.VoiceAttention.conversation.waitingChanged = io.panelassistant.android.assist.ThinkingSound(
            wanted = { config().voiceThinkingSound && !volume().isMuted() },
            play = io.panelassistant.android.assist.VoiceAttention::playThinking,
            stop = io.panelassistant.android.assist.VoiceAttention::stopThinking,
            onSounding = { playbackActivity.set("thinking", it) },
        )::waiting
        voiceStateAuthority.setChangeListener { stream ->
            val state = voiceStateAuthority.current()
            io.panelassistant.android.assist.VoiceAttention.phase(state, stream != null && voiceStream.isBroadcast(stream))
            media.hold(io.panelassistant.android.media.PanelMediaPlayer.Hold.VOICE, state.inTurn)
        }
        microphoneMute.start(scope)
    }

    fun submitNotificationAudio(owner: Any, url: String?, critical: Boolean, fresh: () -> Boolean, eligible: () -> Boolean): Long? {
        if (!::audio.isInitialized || standingDown() || teardownBoundary.isStopping) return null
        return audio.submitNotification(owner, url, critical, fresh, eligible)
    }

    /** The chime of a notification, for a call that rings on this panel's screen; a ring that waits behind another is one too late. */
    fun ring() {
        submitNotificationAudio(this, null, critical = false, fresh = { true }) { true }
    }

    fun cancelNotificationAudio(owner: Any) {
        if (::audio.isInitialized) audio.cancelNotifications(owner)
    }

    /** Listen for voice settings and start the assistant; called on the runtime lane at startup. */
    fun start() {
        config().registerChangeListener(voicePrefsListener)
        voiceForegroundRetry = {
            voice.retryStart()
            roomNoise.refresh()
        }
        scope.launch { if (!teardownBoundary.isStopping) voice.start() }
        androidx.core.content.ContextCompat.registerReceiver(
            service, volumeChangeReceiver,
            android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply { addAction(STREAM_MUTE_CHANGED_ACTION) },
            // A system broadcast: exported, as NavbarController registers it.
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        scope.launch { if (!teardownBoundary.isStopping) roomNoise.refresh() }
    }

    /** Re-arm the assistant after the wake-word models change. */
    /**
     * The owner's microphone mute moved: the shared capture closes or reopens first, then the panel reports
     * it and the voice assistant disarms or arms. The coordinator is told directly as well, because the
     * watch reports only a change of the combined reading, and an owner mute on top of Android's is none.
     */
    private fun microphoneMuteChanged() {
        if (teardownBoundary.isStopping) return
        if (::sharedMicrophone.isInitialized) sharedMicrophone.holdChanged()
        if (config().microphoneMute) closeToOthers()
        microphoneMute.refresh()
        if (::voice.isInitialized) voice.microphoneMuteChanged()
    }

    /** Muted: whoever hears this room from a press here stops hearing it. */
    private fun closeToOthers() {
        PanelBroadcast.current?.close(PanelBroadcast.Cause.MUTED)
        SoundLink.current?.close(SoundLink.End.MUTED)
    }

    /** No voice turn is running and none of the panel's own sounds played in the last minute. */
    fun isQuiet(): Boolean = !voiceStateAuthority.current().inTurn &&
        !playbackActivity.playedSince(System.nanoTime() - 60_000_000_000L)

    fun restartVoice() {
        voice.start()
        panelAssistantVoice.configurationChanged()
    }

    /** Stop admitting playback and stop the media player; ordinary teardown and a process boundary alike. */
    fun closeAdmission() {
        if (::audio.isInitialized) beginAudioTeardown(audio::closeAdmission, audio::cancelCurrent)
        if (::media.isInitialized) media.halt()
    }

    /** Drain audio playback on the runtime lane; [drained] is what the finalizer later reads. */
    fun closeAudio(deadline: MonotonicDeadline, drained: AtomicBoolean) {
        val audioWaitMs = minOf(deadline.remainingMs(), AUDIO_SHUTDOWN_MS)
        val audioStopped = runCatching {
            audioWaitMs > 0L && kotlinx.coroutines.runBlocking { audio.close(audioWaitMs) }
        }.getOrDefault(false)
        drained.set(audioStopped)
        if (!audioStopped) {
            Log.w(TAG, "audio cleanup exceeded ${AUDIO_SHUTDOWN_MS}ms")
        }
    }

    fun closeVoice(closeOwnerResult: (String, () -> Boolean) -> Unit, deadline: MonotonicDeadline) {
        if (::voice.isInitialized) {
            voiceForegroundRetry = null
            // No page is granted the microphone by a service that is going away.
            io.panelassistant.android.audio.MicrophoneAdmission.reset()
            io.panelassistant.android.assist.DashboardAssist.reset()
            PanelBroadcast.current?.close(PanelBroadcast.Cause.OVER)
            PanelBroadcast.current = null
            SoundLink.current?.close(SoundLink.End.LEFT)
            SoundLink.current = null
            config().unregisterChangeListener(voicePrefsListener)
            runCatching { service.unregisterReceiver(volumeChangeReceiver) }
            io.panelassistant.android.audio.SpeechGain.current = { 1f }
            if (::roomNoise.isInitialized) roomNoise.release()
            closeOwnerResult("voice assistant") { voice.shutdown(deadline.remainingMs()) }
            // A turn that did not end in time must not leave its sound repeating.
            io.panelassistant.android.assist.VoiceAttention.conversation.waitingChanged = null
            io.panelassistant.android.assist.VoiceAttention.stopThinking()
        }
    }

    fun closeSharedMicrophone(closeOwnerResult: (String, () -> Boolean) -> Unit, deadline: MonotonicDeadline) {
        if (::sharedMicrophone.isInitialized) closeOwnerResult("shared microphone") {
            sharedMicrophone.shutdown(deadline.remainingMs())
        }
    }

    /** What the state core reads from this owner. */
    fun stateInputs() = StateAudioInputs(
        media = media.takeIf { profile().hasSpeaker },
        microphoneOffered = microphonePresence().offered,
    )

    /** What commands drive on this owner. */
    fun commandInputs() = CommandAudioInputs(
        hasMicrophone = microphonePresence().offered,
        media = media.takeIf { profile().hasSpeaker },
        onRoomNoiseConfigChanged = { roomNoiseChanged() },
    )

    /** What the HTTP surface drives on this owner. */
    fun serverInputs() = ServerAudioInputs(
        playAudio = audio::submit,
        assistPipelines = io.panelassistant.android.assist.HaAssistPipelineDirectory(config()),
        voiceTest = io.panelassistant.android.assist.VoiceTestTrigger { voice.trigger() },
        voiceDiagnostics = io.panelassistant.android.assist.VoiceDiagnosticsControl.following { voice },
        voiceMicrophone = { voice.microphoneStatus().copy(route = captureRoute()) },
        wakeClips = wakeClips,
        wakeWords = wakeWordCatalog,
        onWakeWordsChanged = { restartVoice() },
    )

    companion object {
        private const val TAG = PaneldService.TAG
        private const val VOICE_SETTINGS_COALESCE_MS = 300L
        // AudioManager.STREAM_MUTE_CHANGED_ACTION, which the SDK hides.
        private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"

        // The running service, if any, for the activity's foreground signal. Android refuses a
        // microphone foreground service started from the background, so a claim the platform refused
        // is retried the moment the panel's own activity comes forward, rather than only on the
        // coordinator's slower timer.
        @Volatile private var voiceForegroundRetry: (() -> Unit)? = null

        /** Called by the dashboard when it becomes visible. Inert when no service or no coordinator. */
        fun notifyActivityForeground() {
            voiceForegroundRetry?.invoke()
        }

        private const val AUDIO_SHUTDOWN_MS = 2_000L
    }
}

/** Clears the wake clips' end time unless an account has opted in since [io.panelassistant.android.assist.WakeClips] dropped the earlier one. */
internal fun Config.endWakeClipConsent(unclaimed: () -> Boolean) = synchronizedTransaction {
    if (unclaimed()) edit { putLong("voice_wake_clips_until", 0L) }
}

/** The service's existing configuration subscription also resumes ownership after first setup. */
internal fun serviceConfigurationListener(
    reconfigure: (Set<String>) -> Unit,
    wakeClipsChanged: () -> Unit = {},
    microphoneMuteChanged: () -> Unit = {},
    voiceSettingsChanged: () -> Unit,
): android.content.SharedPreferences.OnSharedPreferenceChangeListener =
    android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == HaConnectionRoutes.EPOCH_KEY || key == SETUP_EVER_COMPLETED_PREF ||
            (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY && (key == "home_dashboard" || key == "dashboard_launch_path"))) {
            reconfigure(setOf(key))
        }
        // Wake clips read their end time as frames arrive; changing it never rearms the listener, but binds it to the
        // account configured now.
        if (key == "voice_wake_clips_until") wakeClipsChanged()
        // The owner's mute closes capture at once; it is not a voice setting and never restarts the listener.
        if (key == "microphone_mute") microphoneMuteChanged()
        // The wake and thinking sounds are read as each listen or wait starts, so they never restart the listener either.
        if (key != null && key.startsWith("voice_") && key != "voice_wake_clips_until" && key != "voice_thinking_sound" &&
            key != "voice_wake_chime") voiceSettingsChanged()
        // Panel Assistant's central voice record replaces three of them.
        if (key == io.panelassistant.android.assist.CentralVoice.PREF) voiceSettingsChanged()
    }
