package it.fast4x.riplay.extensions.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import it.fast4x.riplay.R
import it.fast4x.riplay.enums.PopupType
import it.fast4x.riplay.ui.components.themed.SmartMessage
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import timber.log.Timber

private const val SINGLE_SHOT_TIMEOUT_MS = 15_000L
private const val ON_DEVICE_CHECK_TIMEOUT_MS = 1_500L
private const val HANDS_FREE_TIMEOUT_MS = 12_000L
private const val FOLLOW_UP_TIMEOUT_MS = 6_000L
private const val RESTART_DELAY_MS = 800L
private const val SILENCE_RESTART_DELAY_MS = 250L
private const val DETECTOR_RETRY_DELAY_MS = 1_000L
private const val DETECTOR_RELEASE_DELAY_MS = 120L
private const val PLAYBACK_SETTLE_DELAY_MS = 600L
private const val RESUME_AFTER_COMMAND_DELAY_MS = 150L
private const val PAUSE_HOLD_WINDOW_MS = 3_000L
private const val PAUSE_HOLD_POLL_MS = 200L
private const val PAUSE_HOLD_RETRY_GAP_MS = 400L
private const val FAILURE_BACKOFF_MS = 1_200L
private const val MAX_CONSECUTIVE_FAILURES = 4
private const val MAX_DETECTOR_FAILURES = 5

/**
 * While the song plays the microphone can also hear the music, so a lyric
 * containing "play" or "stop" could occasionally be transcribed and executed
 * as a real command. With this flag the bare-command selection stays enabled
 * (as the hands-free spec wants: direct "play", "pause", "next"... without a
 * wake word); flip it to false to require the wake word ("RiPlay", "Ciao
 * RiPlay") whenever a song is playing.
 */
private const val ALLOW_BARE_COMMANDS_WHILE_PLAYING = true

/**
 * The recognizer language: the app language when the parser understands it
 * (English or Hungarian), English otherwise. Following the device language
 * blindly does not work: on a device set to Italian the default recognizer
 * transcribed the English commands through the wrong model — "play" came back
 * as "plei" and "next" as "ness" — and the parser matched nothing.
 */
private fun commandLanguageTag(): String {
    val appLocale = AppCompatDelegate.getApplicationLocales().get(0) ?: Locale.getDefault()
    return VoiceCommandLanguage.recognizerTag(appLocale.language)
}

/**
 * Owns the [SpeechRecognizer] used for playback voice commands.
 *
 * Supports one command at a time ([startListening]) and an optional hands-free
 * loop ([setHandsFreeMode]) that keeps running while the player is in the
 * foreground, stopping on lifecycle pause and restarting on resume.
 *
 * Hands-free behaviour depends on the playback state:
 *
 * - While a song is playing, listening is gated by [SpeechStartDetector]: the
 *   microphone is only handed to the system recognizer once somebody starts
 *   speaking. The recognizer itself asks for exclusive audio focus, so
 *   Chromium/ExoPlayer pause the song for the duration of a command. Keeping
 *   the recognizer open all the time made the song stop again and again; the
 *   detector takes no audio focus and lets playback continue while it waits.
 *   The detector capture is aborted within one captured frame (~20 ms) as soon
 *   as playback stops, hands-free is switched off or the app goes to the
 *   background, so stopping a song manually immediately returns hands-free to
 *   the direct listening style below instead of leaving a mute capture open.
 * - While nothing is playing (player open, song paused) the recognizer listens
 *   directly, without the detector: audio focus cannot pause a song that is
 *   not running and the gate would only add seconds of warmup before the
 *   first word was even considered. This is what makes short commands such as
 *   "play" or "next" work reliably with no wake word.
 *
 * [isMicMonitoring] is true the whole time the hands-free loop is guarding the
 * microphone — both while the raw capture waits for a voice and while a
 * recognition session runs. The player button binds to it together with
 * [isListening], so the app shows the same "microphone in use" the system
 * privacy indicator shows instead of a button that looks switched off while
 * an invisible capture holds the mic.
 *
 * After every hands-free recognition session that did not execute an explicit
 * pause the song is resumed through [resumePlayback], so a failed or
 * unrecognized attempt no longer leaves the player stuck in silence.
 *
 * Every listening session gets its own recognizer. Reusing one recognizer and
 * calling `cancel()` right before the next `startListening()` looks harmless,
 * but the cancel-related callback can arrive after the next session has
 * started. That old callback used to complete the new session immediately,
 * which made hands-free mode open and close the microphone in a tight loop.
 */
class VoiceCommandController internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    internal var onTranscript: suspend (String, Boolean) -> Unit,
) {

    var isListening by mutableStateOf(false)
        private set

    var isHandsFree by mutableStateOf(false)
        private set

    /**
     * True while the hands-free loop is alive and guarding the microphone:
     * during the raw-capture wait for a voice, and between recognition
     * sessions. UI binds the microphone button to [isListening] ||
     * [isMicMonitoring] so the button reflects the same microphone usage the
     * system privacy indicator reports.
     */
    var isMicMonitoring by mutableStateOf(false)
        private set

    internal var requestPermission: (() -> Unit)? = null
    internal var onHandsFreeAborted: (() -> Unit)? = null
    internal var onRecognitionUnavailable: (() -> Unit)? = null

    /**
     * A button-started session ended without a transcript. Without this the
     * button simply went dark and the user could not tell whether the command
     * was not heard, cut off or rejected by the recognizer. [errorCode] is the
     * [SpeechRecognizer] error, null when nothing was said before the timeout.
     */
    internal var onNothingRecognized: ((errorCode: Int?) -> Unit)? = null
    internal var isPlaybackRunning: () -> Boolean = { false }

    /**
     * Reasserts playback after a recognition session. The system recognizer
     * takes exclusive audio focus, so Chromium pauses the song while the mic is
     * open; resuming here keeps "Hello, next" from leaving the player stopped.
     * Explicit pause commands never call it.
     */
    internal var resumePlayback: (() -> Unit)? = null

    /**
     * Pauses the song again after a "pause" command. Chromium pauses the
     * YouTube iframe when the recognizer takes the audio focus and resumes it
     * by itself when the focus comes back, which can be after the command has
     * already paused the player: the toast said "Paused" but the song played
     * on. See [holdPauseAfterCommand].
     */
    internal var pausePlayback: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Whether the on-device model of a recognizer language is installed, per
     * language tag. Asked once per language (Android 13+).
     */
    private val onDeviceModelInstalled = mutableMapOf<String, Boolean>()
    private val speechStartDetector = SpeechStartDetector(context)

    private var session: ListenSession? = null
    private var handsFreeJob: Job? = null
    private var singleShotJob: Job? = null
    private var isForeground = true
    private var waitingForPermission = false

    private enum class ListenOutcome { Result, Silence, Permission, Unavailable, Error }

    private data class ListenResult(
        val hypotheses: List<String>,
        val outcome: ListenOutcome,
        /** The [SpeechRecognizer] error code when the recognizer reported one. */
        val errorCode: Int? = null,
    )

    private class ListenSession(
        val recognizer: SpeechRecognizer,
        val continuation: CancellableContinuation<ListenResult>,
    ) {
        var cleaned = false
    }

    fun startListening() {
        if (isListening || singleShotJob?.isActive == true) return
        val resumeHandsFree = isHandsFree
        val previousHandsFreeJob = handsFreeJob
        stopHandsFreeLoop()

        singleShotJob = scope.launch {
            // Let the detector release the microphone before the recognizer
            // asks for it; otherwise the session fails with ERROR_AUDIO.
            previousHandsFreeJob?.join()
            delay(DETECTOR_RELEASE_DELAY_MS)

            // The recognizer pauses the song while it owns the audio focus.
            // Remember whether it was playing so a command can restore it.
            var shouldResume = isPlaybackRunning()
            var paused = false
            val result = listenOnce(SINGLE_SHOT_TIMEOUT_MS, briefSilenceHints = shouldResume)
            var transcript = result.hypotheses.firstOrNull()
            // "Játszd le ... a Hello című dalt": the recognizer often ends the
            // session in the pause after the verb. A bare "play" while the song
            // was playing cannot mean "resume", so listen for the rest.
            if (transcript != null && shouldResume && VoiceCommandParser.isBarePlayVerb(transcript)) {
                val rest = listenOnce(FOLLOW_UP_TIMEOUT_MS, briefSilenceHints = true)
                    .hypotheses.firstOrNull()
                if (rest != null) transcript = "$transcript $rest"
            }
            if (transcript != null) {
                if (VoiceCommandParser.parse(transcript) == VoiceCommand.Pause) {
                    shouldResume = false
                    paused = true
                }
                runCommand(transcript, handsFree = false)
            } else if (result.outcome == ListenOutcome.Silence || result.outcome == ListenOutcome.Error) {
                Timber.d("VoiceCommandController nothing recognized (error=%s)", result.errorCode)
                runCatching { onNothingRecognized?.invoke(result.errorCode) }
            }
            resumePlaybackIfNeeded(shouldResume)
            if (paused) holdPauseAfterCommand()

            if (resumeHandsFree && isHandsFree && isForeground) startHandsFreeLoop()
        }
    }

    fun setHandsFreeMode(enabled: Boolean) {
        isHandsFree = enabled
        if (enabled) startHandsFreeLoop() else stopHandsFreeLoop()
    }

    fun stopListening() {
        isHandsFree = false
        stopHandsFreeLoop()
        singleShotJob?.cancel()
        singleShotJob = null
        cancelPending()
    }

    internal fun onMicrophonePermissionResult(granted: Boolean) {
        if (!granted) {
            waitingForPermission = false
            if (isHandsFree) {
                isHandsFree = false
                onHandsFreeAborted?.invoke()
            }
            return
        }
        if (waitingForPermission || isHandsFree) {
            waitingForPermission = false
            if (isHandsFree) startHandsFreeLoop() else startListening()
        }
    }

    internal fun onPause() {
        isForeground = false
        stopHandsFreeLoop()
        singleShotJob?.cancel()
        singleShotJob = null
        cancelPending()
    }

    internal fun onResume() {
        isForeground = true
        if (isHandsFree) startHandsFreeLoop()
    }

    fun destroy() {
        isHandsFree = false
        stopHandsFreeLoop()
        singleShotJob?.cancel()
        singleShotJob = null
        cancelPending()
    }

    private suspend fun runCommand(transcript: String, handsFree: Boolean) {
        if (transcript.isBlank()) return
        Timber.d("VoiceCommandController heard: %s (handsFree=%s)", transcript, handsFree)
        runCatching { onTranscript(transcript, handsFree) }
            .onFailure { Timber.e(it, "VoiceCommandController command failed for: $transcript") }
    }

    private fun startHandsFreeLoop() {
        if (!isHandsFree || !isForeground) return
        if (handsFreeJob?.isActive == true) return

        handsFreeJob = scope.launch {
            // The loop stays alive across detection waits and recognition
            // sessions; the flag lets the UI keep the microphone button lit
            // the whole time instead of flickering between the two phases.
            isMicMonitoring = true
            try {
                handsFreeLoop()
            } finally {
                isMicMonitoring = false
            }
        }
    }

    private suspend fun handsFreeLoop() {
        var failures = 0
        var detectorFailures = 0

        while (currentCoroutineContext().isActive && isHandsFree && isForeground) {
                if (!hasMicrophonePermission()) {
                    if (!waitingForPermission) {
                        waitingForPermission = true
                        requestPermission?.invoke()
                    }
                    break
                }

                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    Timber.w("VoiceCommandController speech recognition not available")
                    isHandsFree = false
                    onRecognitionUnavailable?.invoke()
                    onHandsFreeAborted?.invoke()
                    break
                }

                // Nothing playing: the recognizer owns the microphone
                // directly, no detector in between. Audio focus cannot pause a
                // song that is not running and the gate would only add
                // seconds of warmup before the first word was even considered,
                // so the session starts instantly and short commands such as
                // "play" or "next" arrive complete.
                //
                // While the song plays, wait for a voice with the raw capture
                // detector first: the recognizer asks for exclusive audio
                // focus and Chromium would pause the song for every session.
                var shouldResume = false
                if (isPlaybackRunning()) {
                    // Give the echo canceler a moment to converge after a
                    // resume so the first beat does not look like speech.
                    delay(PLAYBACK_SETTLE_DELAY_MS)
                    if (!currentCoroutineContext().isActive || !isHandsFree || !isForeground) break

                    val detected = withContext(Dispatchers.IO) {
                        // Cooperatively abort the capture the moment playback
                        // stops, hands-free is switched off or the app goes to
                        // the background: the detector releases the microphone
                        // within one frame and the loop re-evaluates the state
                        // (playback stopped -> back to direct listening).
                        speechStartDetector.awaitSpeech {
                            !isActive || !isHandsFree || !isForeground ||
                                !isPlaybackRunning()
                        }
                    }
                    if (!currentCoroutineContext().isActive || !isHandsFree || !isForeground) break
                    when (detected) {
                        DetectOutcome.Speech -> Unit
                        DetectOutcome.Timeout -> {
                            // The capture was aborted, not failed: re-evaluate
                            // the playback state at the top of the loop. This
                            // is what makes a manually stopped song switch to
                            // direct listening right away.
                            continue
                        }
                        DetectOutcome.Failed -> {
                            detectorFailures++
                            Timber.w(
                                "VoiceCommandController voice detector failed (%s)",
                                detectorFailures
                            )
                            if (detectorFailures >= MAX_DETECTOR_FAILURES) {
                                isHandsFree = false
                                onHandsFreeAborted?.invoke()
                                break
                            }
                            delay(DETECTOR_RETRY_DELAY_MS)
                            continue
                        }
                    }
                    detectorFailures = 0

                    // The song may have stopped (or been stopped) while the
                    // capture waited: fall back to the direct listening style
                    // immediately instead of recognizing over nothing.
                    if (!isPlaybackRunning()) continue

                    delay(DETECTOR_RELEASE_DELAY_MS)
                    // The detector heard a voice, so the recognizer is about to
                    // take the audio focus and Chromium will pause the iframe.
                    // Remember whether the song was playing before that happens.
                    shouldResume = isPlaybackRunning()
                }

                val result = listenOnce(HANDS_FREE_TIMEOUT_MS, briefSilenceHints = shouldResume)
                var executed = false
                var paused = false

                // While the song plays the microphone can also hear the music:
                // lyrics containing "play" or "stop" must not run as commands,
                // so the first selection can be limited to wake-word phrases.
                // The follow-up window after a wake word always accepts bare
                // commands — that is the "RiPlay ... next" conversation.
                val selection = VoiceCommandParser.selectHandsFree(
                    result.hypotheses,
                    requireWakeWord = !ALLOW_BARE_COMMANDS_WHILE_PLAYING
                )
                when (selection) {
                    is HandsFreeSelection.Command -> {
                        if (VoiceCommandParser.parse(selection.text) == VoiceCommand.Pause) {
                            shouldResume = false
                            paused = true
                        }
                        runCommand(selection.text, handsFree = true)
                        executed = true
                    }
                    HandsFreeSelection.WakeWordOnly -> {
                        // The user usually says the command right after the wake
                        // word. Keep a short session open so "Hello ... next"
                        // split across two recognitions still works.
                        val followUp = listenOnce(FOLLOW_UP_TIMEOUT_MS, briefSilenceHints = shouldResume)
                        val followSelection =
                            VoiceCommandParser.selectHandsFree(followUp.hypotheses)
                        if (followSelection is HandsFreeSelection.Command) {
                            if (VoiceCommandParser.parse(followSelection.text) ==
                                VoiceCommand.Pause
                            ) {
                                shouldResume = false
                                paused = true
                            }
                            runCommand(followSelection.text, handsFree = true)
                            executed = true
                        }
                    }
                    HandsFreeSelection.Ignore -> Unit
                }

                // Speech without a usable command must not leave the song
                // stopped either: only an explicit "pause"/"stop" may do that.
                val recognizerRan = result.outcome == ListenOutcome.Result ||
                        result.outcome == ListenOutcome.Silence ||
                        result.outcome == ListenOutcome.Error
                resumePlaybackIfNeeded(shouldResume && recognizerRan)
                if (paused) holdPauseAfterCommand()

                failures = if (result.outcome == ListenOutcome.Error) failures + 1 else 0
                when (result.outcome) {
                    ListenOutcome.Permission -> {
                        Timber.w("VoiceCommandController hands-free paused: waiting for microphone permission")
                        break
                    }
                    ListenOutcome.Unavailable -> {
                        Timber.w("VoiceCommandController hands-free stopped: recognition unavailable")
                        isHandsFree = false
                        onHandsFreeAborted?.invoke()
                        break
                    }
                    ListenOutcome.Error -> {
                        if (failures >= MAX_CONSECUTIVE_FAILURES) {
                            Timber.w("VoiceCommandController hands-free stopped after $failures failures")
                            isHandsFree = false
                            onHandsFreeAborted?.invoke()
                            break
                        }
                        delay(FAILURE_BACKOFF_MS * failures)
                    }
                    // Silence and timeouts are normal while waiting for a command.
                    ListenOutcome.Result, ListenOutcome.Silence -> {
                        delay(if (executed) RESTART_DELAY_MS else SILENCE_RESTART_DELAY_MS)
                    }
                }
            }
    }

    private fun stopHandsFreeLoop() {
        handsFreeJob?.cancel()
        handsFreeJob = null
    }

    /**
     * Keeps an explicit "pause" in effect while the recognizer hands the audio
     * focus back: if Chromium restarts the song within a short window, pause
     * it again.
     */
    private suspend fun holdPauseAfterCommand() {
        val pause = pausePlayback ?: return
        val deadline = System.currentTimeMillis() + PAUSE_HOLD_WINDOW_MS
        while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadline) {
            delay(PAUSE_HOLD_POLL_MS)
            if (isPlaybackRunning()) {
                Timber.d("VoiceCommandController: playback restarted after pause, pausing again")
                runCatching { pause() }
                    .onFailure { Timber.w(it, "VoiceCommandController could not pause playback") }
                delay(PAUSE_HOLD_RETRY_GAP_MS)
            }
        }
    }

    private suspend fun resumePlaybackIfNeeded(enabled: Boolean) {
        if (!enabled) return
        delay(RESUME_AFTER_COMMAND_DELAY_MS)
        if (!coroutineContext.isActive) return
        runCatching { resumePlayback?.invoke() }
            .onFailure { Timber.w(it, "VoiceCommandController could not resume playback") }
    }

    /**
     * Runs one recognition session.
     *
     * @param briefSilenceHints when true the session is told to return as soon
     *   as the command is finished (short silence timeouts). This is wanted
     *   while a song plays, because the recognizer owns the audio focus and
     *   the song stays paused for the whole session. When nothing plays there
     *   is nothing to restore, so the system default timeouts are used: each
     *   session covers several seconds more, the microphone is re-opened less
     *   often and the privacy indicator blinks far less while hands-free waits
     *   in silence.
     */
    private suspend fun listenOnce(
        timeoutMs: Long,
        briefSilenceHints: Boolean,
    ): ListenResult {
        if (!hasMicrophonePermission()) {
            if (!waitingForPermission) {
                waitingForPermission = true
                requestPermission?.invoke()
            }
            return ListenResult(emptyList(), ListenOutcome.Permission)
        }

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Timber.w("VoiceCommandController speech recognition not available")
            onRecognitionUnavailable?.invoke()
            return ListenResult(emptyList(), ListenOutcome.Unavailable)
        }

        val recognizer = createRecognizer()
            ?: return ListenResult(emptyList(), ListenOutcome.Unavailable)

        val result = withTimeoutOrNull(timeoutMs) {
            awaitUtterance(recognizer, briefSilenceHints, preferOffline(commandLanguageTag()))
        }
        if (result != null) return result

        // The timeout cancelled awaitUtterance. Clean up synchronously so a
        // following session cannot start while the old recognizer still owns
        // the microphone.
        runOnMain { session?.let { cleanupSession(it, cancel = true) } }
        Timber.d("VoiceCommandController listening timed out")
        return ListenResult(emptyList(), ListenOutcome.Silence)
    }

    private suspend fun createRecognizer(): SpeechRecognizer? =
        withContext(Dispatchers.Main.immediate) {
            runCatching { SpeechRecognizer.createSpeechRecognizer(context) }
                .onFailure { Timber.e(it, "VoiceCommandController could not create recognizer") }
                .getOrNull()
        }

    /**
     * Prefers the on-device model when it is installed for [languageTag].
     *
     * Short Hungarian commands were recognized but a longer sentence such as
     * "Játszd le a Hello című dalt" failed with ERROR_NETWORK: the recognizer
     * sent it to its server even though the device had the Hungarian model
     * (Gboard voice typing transcribed the same sentence offline). The
     * on-device model is also faster and works without a connection.
     */
    private suspend fun preferOffline(languageTag: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        onDeviceModelInstalled[languageTag]?.let { return it }
        val installed = withTimeoutOrNull(ON_DEVICE_CHECK_TIMEOUT_MS) {
            checkOnDeviceModel(languageTag)
        }
        // A timeout is not cached: the next session asks again.
        if (installed != null) onDeviceModelInstalled[languageTag] = installed
        Timber.d("VoiceCommandController on-device model for %s installed=%s", languageTag, installed)
        return installed == true
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun checkOnDeviceModel(languageTag: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val checker = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }
                    .getOrNull()
                if (checker == null) {
                    continuation.resume(false)
                    return@suspendCancellableCoroutine
                }
                val language = languageTag.substringBefore('-')
                val done = { installed: Boolean ->
                    runCatching { checker.destroy() }
                    if (continuation.isActive) continuation.resume(installed)
                }
                continuation.invokeOnCancellation { runOnMain { runCatching { checker.destroy() } } }
                runCatching {
                    checker.checkRecognitionSupport(
                        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag),
                        ContextCompat.getMainExecutor(context),
                        object : RecognitionSupportCallback {
                            override fun onSupportResult(support: RecognitionSupport) {
                                done(
                                    support.installedOnDeviceLanguages.any {
                                        it.equals(languageTag, ignoreCase = true) ||
                                            it.substringBefore('-').equals(language, ignoreCase = true)
                                    }
                                )
                            }

                            override fun onError(error: Int) = done(false)
                        }
                    )
                }.onFailure { done(false) }
            }
        }

    private suspend fun awaitUtterance(
        recognizer: SpeechRecognizer,
        briefSilenceHints: Boolean,
        preferOffline: Boolean,
    ): ListenResult =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val listenSession = ListenSession(recognizer, continuation)
                recognizer.setRecognitionListener(
                    object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            if (session === listenSession) isListening = true
                        }

                        override fun onBeginningOfSpeech() = Unit

                        override fun onRmsChanged(rmsdB: Float) = Unit

                        override fun onBufferReceived(buffer: ByteArray?) = Unit

                        override fun onEndOfSpeech() = Unit

                        override fun onError(error: Int) {
                            Timber.d("VoiceCommandController recognizer error %s", error)
                            finishSession(listenSession, emptyList(), errorOutcome(error), error)
                        }

                        override fun onResults(results: Bundle?) {
                            finishSession(
                                listenSession,
                                recognitionHypotheses(results),
                                ListenOutcome.Result
                            )
                        }

                        override fun onPartialResults(partialResults: Bundle?) = Unit

                        override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    }
                )

                session = listenSession
                isListening = true

                // Cancellation can arrive from the timeout executor or the
                // lifecycle thread. SpeechRecognizer must only be used from the
                // main thread, so hand the cleanup back to it.
                continuation.invokeOnCancellation {
                    runOnMain { cleanupSession(listenSession, cancel = true) }
                }

                runCatching { recognizer.startListening(recognitionIntent(briefSilenceHints, preferOffline)) }
                    .onFailure {
                        Timber.e(it, "VoiceCommandController could not start listening")
                        finishSession(listenSession, emptyList(), ListenOutcome.Error)
                    }
            }
        }

    private fun finishSession(
        target: ListenSession,
        hypotheses: List<String>,
        outcome: ListenOutcome,
        errorCode: Int? = null,
    ) {
        runOnMain {
            if (session !== target) return@runOnMain
            cleanupSession(target, cancel = false)
            if (target.continuation.isActive) {
                target.continuation.resume(ListenResult(hypotheses, outcome, errorCode))
            }
        }
    }

    private fun cleanupSession(target: ListenSession, cancel: Boolean) {
        if (target.cleaned) return
        target.cleaned = true
        if (session === target) {
            session = null
            isListening = false
        }
        if (cancel) {
            runCatching { target.recognizer.cancel() }
                .onFailure { Timber.w(it, "VoiceCommandController could not cancel recognizer") }
        }
        runCatching { target.recognizer.destroy() }
            .onFailure { Timber.w(it, "VoiceCommandController could not destroy recognizer") }
    }

    private fun cancelPending() {
        runOnMain {
            session?.let { cleanupSession(it, cancel = true) }
        }
    }

    private fun recognitionHypotheses(results: Bundle?): List<String> =
        results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.mapNotNull { hypothesis ->
                hypothesis.trim().takeIf { it.isNotEmpty() }
            }
            ?.distinct()
            ?.take(5)
            ?: emptyList()

    private fun errorOutcome(error: Int): ListenOutcome = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ListenOutcome.Silence
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ListenOutcome.Permission
        else -> ListenOutcome.Error
    }

    private fun recognitionIntent(briefSilenceHints: Boolean, preferOffline: Boolean): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        // Pin the recognizer to a language the parser understands, see
        // commandLanguageTag().
        val languageTag = commandLanguageTag()
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        if (preferOffline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        putStringArrayListExtra(
            RecognizerIntent.EXTRA_BIASING_STRINGS,
            ArrayList(VoiceCommandLanguage.biasingStrings(languageTag))
        )
        // While a song plays the recognizer holds the audio focus and the song
        // stays paused for the whole session: return the result promptly once
        // the command is finished. When nothing plays the hints are omitted so
        // each session lasts longer and the microphone is re-opened less often.
        if (briefSilenceHints) {
            // Long enough for the natural pause between "Játszd le" and the
            // title, which 1 s / 0.7 s cut off.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1_200L
            )
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }
}

@Composable
fun rememberVoiceCommandController(
    isPlaybackRunning: () -> Boolean = { false },
    onTranscript: suspend (String, Boolean) -> Unit,
): VoiceCommandController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val controller = remember(context) {
        VoiceCommandController(context.applicationContext, scope, onTranscript)
    }

    val currentOnTranscript by rememberUpdatedState(onTranscript)
    val currentIsPlaybackRunning by rememberUpdatedState(isPlaybackRunning)
    SideEffect {
        controller.onTranscript = currentOnTranscript
        controller.isPlaybackRunning = { currentIsPlaybackRunning() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        controller.onMicrophonePermissionResult(granted)
        if (!granted) {
            SmartMessage(
                message = context.resources .getString(R.string.voice_microphone_permission_denied),
                type = PopupType.Error,
                context = context
            )
        }
    }

    DisposableEffect(controller) {
        controller.requestPermission = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        onDispose { controller.requestPermission = null }
    }

    DisposableEffect(controller, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> controller.onPause()
                Lifecycle.Event.ON_RESUME -> controller.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            controller.onResume()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.onPause()
        }
    }

    DisposableEffect(controller) {
        onDispose { controller.destroy() }
    }

    return controller
}
