package cl.utem.asistente.biometrico.senior.viewmodel

/**
 * SpeechViewModel.kt
 * App: Asistente Biométrico Senior | Caso 12 - UTEM INFO8
 *
 * ============================================================================
 * ARCHITECTURE: MVVM (Model - View - ViewModel)
 * ============================================================================
 * This class is the "ViewModel" layer. Its two core responsibilities are:
 *
 * 1. STATE MANAGEMENT: Holds and exposes UI state via a StateFlow<SpeechUiState>.
 *    The View (MainActivity/Composables) observes this Flow and recomposes
 *    reactively — the ViewModel never holds a reference to the View.
 *
 * 2. HARDWARE ORCHESTRATION: Manages the complete lifecycle of the
 *    SpeechRecognizer hardware interface: creation, use, and destruction.
 *    Hardware resources are NEVER managed in the Activity layer to prevent
 *    leaks caused by Activity recreation (e.g., screen rotation).
 *
 * WHY AndroidViewModel (not ViewModel)?
 * AndroidViewModel is a subclass that holds a reference to the Application context.
 * This is necessary to call getSystemService() for the Vibrator without needing
 * an Activity context. Using Application context (not Activity context) prevents
 * memory leaks, because the Application lives as long as the process itself.
 *
 * OOM KILLER DEFENSE STRATEGY:
 * The Linux OOM Killer (kernel/oom_kill.c) selects victim processes using:
 *   oom_score = (RSS * 1000 / total_RAM) + oom_score_adj
 * We keep our RSS (Resident Set Size in LPDDR) low by:
 *   a) Releasing SpeechRecognizer immediately after each recognition cycle.
 *   b) Not using largeHeap (see AndroidManifest.xml).
 *   c) Nulling all native resource references to allow ART GC sweeps.
 */

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

// =============================================================================
// UI STATE — SEALED CLASS (State Machine Definition)
// =============================================================================

/**
 * SpeechUiState: Defines all valid, mutually exclusive states of the application.
 *
 * DESIGN RATIONALE:
 * A sealed class forces every state consumer (the Compose UI) to handle ALL possible
 * states via exhaustive `when` expressions. This eliminates runtime IllegalStateExceptions
 * caused by unhandled UI states — a critical safety property for a senior-facing app
 * where an unexpected crash would be highly disorienting.
 *
 * This replaces a naive Boolean (isListening: Boolean) approach, which would create
 * undefined combined states (isListening=true AND isProcessing=true simultaneously).
 */
sealed class SpeechUiState {

    /** IDLE: No hardware resources are held. The app is consuming minimal memory. */
    object Idle : SpeechUiState()

    /**
     * LISTENING: The SpeechRecognizer is ACTIVE.
     * In this state, the following hardware resources are held:
     * - Microphone ADC (Analog-to-Digital Converter) lock via AudioRecord
     * - Audio session in AudioFlinger (the Android audio server)
     * - An IPC Binder connection to the SpeechRecognitionService process
     */
    object Listening : SpeechUiState()

    /**
     * PROCESSING: Audio captured. Waiting for server transcription result.
     * The ADC lock is released, but the network socket is still open.
     */
    object Processing : SpeechUiState()

    /** SUCCESS: A transcription result was returned by the recognition engine. */
    data class Success(val recognizedText: String) : SpeechUiState()

    /**
     * ERROR: A recoverable error occurred. Contains a user-friendly message.
     * The app remains alive and the user can retry — no crash, no force-close.
     */
    data class Error(val userMessage: String) : SpeechUiState()

    /**
     * PERMISSION_REQUIRED: The RECORD_AUDIO permission was denied by the user.
     * No hardware access is possible. The UI shows a clear explanation.
     */
    object PermissionRequired : SpeechUiState()

    /**
     * NO_HARDWARE: The device does not support SpeechRecognition at all.
     * Distinct from PERMISSION_REQUIRED — a hardware/software capability issue,
     * not a user choice.
     */
    object NoHardwareSupport : SpeechUiState()
}

// =============================================================================
// HAPTIC PATTERNS ENUM
// =============================================================================

/**
 * HapticPattern: Defines the available vibration motor patterns.
 * Using a typed enum instead of raw long arrays prevents invalid configurations
 * and makes call sites self-documenting (performHapticFeedback(HapticPattern.STOP)).
 */
private enum class HapticPattern {
    /** Single firm pulse (150ms). Signals: "Recording STARTED." */
    START,
    /** Double short pulse (80ms + pause + 80ms). Signals: "Recording STOPPED." */
    STOP,
    /** Soft, brief pulse (60ms). Signals: "Action confirmed." */
    CONFIRM
}

// =============================================================================
// VIEWMODEL CLASS
// =============================================================================

class SpeechViewModel(application: Application) : AndroidViewModel(application) {

    // =========================================================================
    // SECTION 1: STATE MANAGEMENT
    // =========================================================================

    /**
     * _uiState: Mutable StateFlow (private — only this class can modify it).
     * StateFlow is a hot, conflated Flow: it always has a value (never null),
     * emits only the latest value to new collectors, and is backed by a
     * coroutine-safe atomic reference internally.
     *
     * It is the single source of truth for the UI. The View layer reads from
     * the immutable public 'uiState' and NEVER writes to it directly.
     */
    private val _uiState: MutableStateFlow<SpeechUiState> =
        MutableStateFlow(SpeechUiState.Idle)

    /**
     * uiState: Immutable StateFlow exposed to the View layer.
     * .asStateFlow() wraps the MutableStateFlow in a read-only interface,
     * enforcing the unidirectional data flow principle of MVVM.
     */
    val uiState: StateFlow<SpeechUiState> = _uiState.asStateFlow()

    // =========================================================================
    // SECTION 2: HARDWARE RESOURCE REFERENCES
    // =========================================================================

    /**
     * speechRecognizer: The primary hardware interface object.
     *
     * WHAT IT ACTUALLY DOES AT THE OS LEVEL:
     * SpeechRecognizer is a client-side proxy for the Android SpeechRecognitionService.
     * When .startListening() is called, it:
     *   1. Calls AudioRecord.startRecording() → opens the microphone ADC hardware stream.
     *   2. Reads PCM (Pulse-Code Modulation) audio frames into a ring buffer in RAM.
     *   3. Applies VAD (Voice Activity Detection) to detect speech onset/offset.
     *   4. On the recognition service side: compresses the audio (Opus/FLAC) and
     *      sends it via HTTPS to Google's cloud ASR servers.
     *   5. Returns results to our RecognitionListener callbacks on the MAIN THREAD.
     *
     * MEMORY MANAGEMENT — NULLABLE BY DESIGN:
     * This reference is nullable ('?') so it can be set to null after destruction.
     * Setting it to null removes the GC root reference, making the SpeechRecognizer
     * object eligible for collection by ART's Concurrent Copying GC.
     * If we held a non-null reference, the GC could never reclaim this object's memory
     * even after destroy() was called, because a live reference would keep it "reachable".
     *
     * THREAD SAFETY NOTE:
     * SpeechRecognizer MUST be created, used, and destroyed on the MAIN THREAD.
     * All calls to this reference in this ViewModel originate from UI event handlers
     * (onClick lambdas in Compose), which always execute on the Main thread (Dispatchers.Main).
     */
    private var speechRecognizer: SpeechRecognizer? = null

    /**
     * vibrator: Hardware interface to the device's vibration motor.
     *
     * Initialized lazily (on first access) using the 'by lazy' delegate.
     * This avoids the cost of a system service lookup (binder call to system_server)
     * until the first time haptic feedback is actually needed.
     *
     * HARDWARE EVOLUTION (API LEVELS):
     * - API < 31: Single Vibrator via Context.VIBRATOR_SERVICE (deprecated API 31+)
     * - API >= 31: VibratorManager for multi-actuator devices (e.g., foldables, wear OS)
     *   which have separate vibrators for different parts of the device chassis.
     */
    private val vibrator: Vibrator by lazy {
        val appContext = getApplication<Application>().applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // API 31+: VibratorManager selects the correct LRA actuator.
            // getDefaultVibrator() returns the primary haptic actuator.
            val manager = appContext
                .getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            // API 24-30: Legacy single Vibrator instance.
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    // =========================================================================
    // SECTION 3: RECOGNITION LISTENER (AUDIO HAL CALLBACK BRIDGE)
    // =========================================================================

    /**
     * recognitionListener: Implements the RecognitionListener interface.
     *
     * This object is the callback bridge between the Audio HAL (Hardware Abstraction Layer)
     * and our application's state machine. All callbacks are delivered on the MAIN THREAD
     * by the Android framework, so we can safely call _uiState.update{} from here without
     * needing coroutines or runOnUiThread{} wrappers.
     *
     * The listener is implemented as an anonymous object to keep it close to the
     * SpeechRecognizer that uses it, making the relationship clear and avoiding
     * the need to pass ViewModel references across class boundaries.
     */
    private val recognitionListener = object : RecognitionListener {

        /**
         * onReadyForSpeech(): The OS confirms the microphone ADC is open and buffering.
         * Transition to LISTENING state. The hardware lock is now held.
         */
        override fun onReadyForSpeech(params: Bundle?) {
            Log.d(TAG, "[HAL] Microphone ADC stream open. AudioRecord buffering PCM data.")
            _uiState.update { SpeechUiState.Listening }
        }

        /**
         * onBeginningOfSpeech(): The VAD (Voice Activity Detector) detected audio energy
         * above the silence threshold. Speech onset confirmed.
         */
        override fun onBeginningOfSpeech() {
            Log.d(TAG, "[VAD] Speech energy threshold exceeded. Utterance started.")
        }

        /**
         * onRmsChanged(): Called ~10 times/second with the current RMS (Root Mean Square)
         * audio level in decibels. Intentionally minimal — processing every frame
         * here would introduce unnecessary work on the main thread.
         */
        override fun onRmsChanged(rmsdB: Float) {
            // Reserved: Could drive a visual audio-level meter without StateFlow overhead.
            // Avoid triggering full recompositions here due to high call frequency.
        }

        /**
         * onBufferReceived(): Raw PCM buffer from the AudioRecord ring buffer.
         * Not used in this implementation. Consuming raw PCM would require significant
         * heap allocation (byte arrays) increasing GC pressure — not needed here.
         */
        override fun onBufferReceived(buffer: ByteArray?) { /* Not needed */ }

        /**
         * onEndOfSpeech(): VAD detected a long enough silence after speech.
         * Audio capture is ending; data is being sent to the recognition server.
         * The ADC lock transitions from "capturing" to "waiting for result".
         */
        override fun onEndOfSpeech() {
            Log.d(TAG, "[VAD] Utterance end detected. Audio buffer sealed. Uploading to ASR server.")
            _uiState.update { SpeechUiState.Processing }
        }

        /**
         * onError(): Called when the OS or recognition engine encounters a failure.
         *
         * OS ERROR HANDLING STRATEGY:
         * This is our primary defense against app crashes due to hardware or network issues.
         * The error 'Int' code maps to SpeechRecognizer constants. We translate each code
         * into a Spanish user-friendly message appropriate for senior users.
         *
         * CRITICAL: We always call releaseSpeechRecognizer() FIRST in the error path.
         * An error means the recognition session is in an undefined state. Attempting
         * to reuse a SpeechRecognizer after an error can cause ANR (Application Not Responding)
         * if the internal AudioRecord session is stuck in a "stopping" state.
         */
        override fun onError(error: Int) {
            Log.e(TAG, "[OS-ERROR] SpeechRecognizer error code: $error")

            val userFriendlyMessage = when (error) {
                SpeechRecognizer.ERROR_AUDIO ->
                    "Error de hardware del micrófono. Verifique que el micrófono esté libre."
                SpeechRecognizer.ERROR_CLIENT ->
                    "Error interno del cliente. Por favor, intente de nuevo."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    "Permisos de micrófono insuficientes. Vaya a Configuración para activarlos."
                SpeechRecognizer.ERROR_NETWORK ->
                    "Sin conexión a Internet. Conéctese a Wi-Fi e intente de nuevo."
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "La conexión tardó demasiado. Verifique su señal de red."
                SpeechRecognizer.ERROR_NO_MATCH ->
                    "No se entendió lo que dijo. Por favor, hable más lento y cerca del teléfono."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                    "El motor de voz está ocupado. Espere un momento e intente de nuevo."
                SpeechRecognizer.ERROR_SERVER ->
                    "Error en el servidor de Google. Intente en unos minutos."
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    "No se detectó voz. Asegúrese de hablar cerca del micrófono."
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
                    "El idioma configurado no es soportado. Revise el idioma del dispositivo."
                else ->
                    "Ocurrió un error inesperado (código: $error). Toque 'Nuevo Dictado' para intentar de nuevo."
            }

            // HARDWARE RELEASE: Free the ADC lock and audio session immediately on error.
            // Staying in an error state with resources held would increase our oom_score.
            releaseSpeechRecognizer()

            _uiState.update { SpeechUiState.Error(userFriendlyMessage) }
        }

        /**
         * onResults(): The recognition engine returned a final transcription.
         *
         * DATA EXTRACTION:
         * The OS packages results in a Bundle with key RESULTS_RECOGNITION.
         * The value is an ArrayList<String> sorted by confidence score (index 0 = highest).
         * We request only 1 result (EXTRA_MAX_RESULTS = 1) to minimize Bundle size and GC work.
         *
         * POST-RESULT RESOURCE RELEASE:
         * After extracting the text string from the Bundle, we IMMEDIATELY release
         * the SpeechRecognizer. There is no reason to hold the hardware binding after
         * the recognition cycle is complete. This is the most impactful single action
         * we can take to keep our RSS (Resident Set Size) low.
         */
        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val bestMatch = matches?.firstOrNull()?.trim() ?: ""

            if (bestMatch.isBlank()) {
                Log.w(TAG, "[ASR] Results received but text was empty or blank.")
                releaseSpeechRecognizer()
                _uiState.update {
                    SpeechUiState.Error("El texto reconocido estaba vacío. Intente hablar más claramente.")
                }
                return
            }

            Log.i(TAG, "[ASR] Recognition successful. Text: \"$bestMatch\"")

            // CRITICAL MEMORY RELEASE: Free native audio buffers and unbind from
            // SpeechRecognitionService after extracting the result string.
            releaseSpeechRecognizer()

            _uiState.update { SpeechUiState.Success(recognizedText = bestMatch) }

            // Haptic confirmation: brief pulse signals success to the user.
            performHapticFeedback(HapticPattern.CONFIRM)
        }

        /**
         * onPartialResults(): Intermediate, unfinished transcriptions.
         * Intentionally ignored to keep the senior UI simple and uncluttered.
         * Frequent partial result updates would cause excessive Compose recompositions.
         */
        override fun onPartialResults(partialResults: Bundle?) { /* Intentionally unused */ }

        /**
         * onEvent(): Reserved for manufacturer-specific or future OS-level events.
         * Not used in the standard Google SpeechRecognizer implementation.
         */
        override fun onEvent(eventType: Int, params: Bundle?) { /* Reserved by OS */ }
    }

    // =========================================================================
    // SECTION 4: PUBLIC API (Called from View Layer / Compose UI)
    // =========================================================================

    /**
     * startListening(): Initiates a new voice recognition session.
     *
     * EXECUTION FLOW:
     * 1. Guard: Returns early if already in LISTENING state (idempotent).
     * 2. Vibration: Trigger haptic feedback (START pattern) via Vibrator HAL.
     * 3. Init: Lazily create SpeechRecognizer instance if not already present.
     * 4. Intent: Build a RecognizerIntent with optimal parameters for senior users.
     * 5. Start: Call .startListening() → AudioRecord.startRecording() → ADC on.
     *
     * MUST BE CALLED ON THE MAIN THREAD.
     * All Compose event handlers (onClick) run on Dispatchers.Main, satisfying this.
     */
    fun startListening() {
        // Guard: Prevent double-starts which would cause ERROR_RECOGNIZER_BUSY
        if (_uiState.value is SpeechUiState.Listening ||
            _uiState.value is SpeechUiState.Processing) {
            Log.w(TAG, "startListening() called while already active. Ignoring duplicate call.")
            return
        }

        // Haptic START signal: 1 firm pulse → "Mic is ON"
        // Provides physical confirmation BEFORE the screen updates, giving immediate feedback.
        performHapticFeedback(HapticPattern.START)

        // Lazy initialization: Create SpeechRecognizer only if not already alive.
        // On first call (or after a release), this establishes the Binder IPC connection.
        if (speechRecognizer == null) {
            if (!initializeSpeechRecognizer()) return // Abort if hardware unavailable
        }

        /**
         * RecognizerIntent: Configures the recognition session parameters.
         * These extras are passed to the SpeechRecognitionService via the Binder call.
         */
        val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            // Language model: FREE_FORM is best for natural, unconstrained dictation.
            // Alternative: LANGUAGE_MODEL_WEB_SEARCH (optimized for short queries).
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )

            // Language: Use system locale (usually es_CL for Chilean users).
            // Explicitly setting "es-CL" improves accuracy for Chilean Spanish vocabulary.
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "es-CL")

            // Silence duration tuning for SENIOR users:
            // Seniors often pause between words. Increasing silence thresholds prevents
            // premature utterance termination (early end-of-speech detection).
            // Default values are ~1500ms and ~1000ms — we increase them significantly.
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                3500L  // Wait 3.5 seconds of silence before ending the session.
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                2500L  // Start considering end-of-speech after 2.5 seconds of silence.
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                1000L  // Do not end the session in less than 1 second.
            )

            // Request only 1 result to minimize Bundle allocation and GC overhead.
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

            // Do NOT show the Google speech recognition dialog (we have our own UI).
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, "cl.utem.asistente.biometrico.senior")
        }

        Log.d(TAG, "[HARDWARE] Calling SpeechRecognizer.startListening(). Microphone ADC will activate.")
        speechRecognizer?.startListening(recognizerIntent)
    }

    /**
     * stopListening(): Manually terminates the active recognition session.
     *
     * Calling .stopListening() signals the SpeechRecognizer to stop capturing audio,
     * seal the buffer, and process whatever was captured. This triggers onEndOfSpeech()
     * followed by onResults() — the normal completion path.
     *
     * This is the user-initiated "Stop" action (as opposed to automatic VAD-based ending).
     */
    fun stopListening() {
        if (_uiState.value !is SpeechUiState.Listening) return

        Log.d(TAG, "[HARDWARE] stopListening() called. Sealing audio buffer.")
        performHapticFeedback(HapticPattern.STOP)
        speechRecognizer?.stopListening()
        // Do NOT release here — onResults() or onError() will handle it.
    }

    /**
     * resetToIdle(): Resets the entire state machine back to the initial Idle state.
     *
     * Called when:
     * - The user taps "Nuevo Dictado" after a Success or Error state.
     * - The Activity's onStop() fires (app going to Background).
     *
     * This is also an OS LIFECYCLE HOOK via MainActivity.onStop().
     * When the app enters Background, Android may demote our process to a lower
     * process category (e.g., from Foreground Service to Cached/Background), increasing
     * our oom_score_adj. Releasing the microphone lock here ensures we do NOT hold
     * a wake lock on audio hardware while invisible, which would:
     * a) Drain the user's battery.
     * b) Block other apps from accessing the microphone.
     * c) Keep our RSS higher than necessary, risking OOM Killer intervention.
     */
    fun resetToIdle() {
        Log.d(TAG, "[LIFECYCLE] resetToIdle() called. Releasing all hardware resources for Background safety.")
        releaseSpeechRecognizer()
        _uiState.update { SpeechUiState.Idle }
    }

    /**
     * setPermissionDenied(): Transitions state when RECORD_AUDIO is not granted.
     * Called by the View layer's permission callback.
     */
    fun setPermissionDenied() {
        Log.w(TAG, "[PERMISSION] RECORD_AUDIO denied by user. Hardware access blocked by OS sandbox.")
        releaseSpeechRecognizer()
        _uiState.update { SpeechUiState.PermissionRequired }
    }

    // =========================================================================
    // SECTION 5: PRIVATE HELPERS
    // =========================================================================

    /**
     * initializeSpeechRecognizer(): Creates a new SpeechRecognizer instance.
     *
     * OS INTERACTION — IPC BINDING:
     * SpeechRecognizer.createSpeechRecognizer() internally calls:
     *   Context.bindService() → ServiceConnection → Binder.transact()
     * This establishes a cross-process IPC channel between our app process and
     * the SpeechRecognitionService process (com.google.android.googlequicksearchbox).
     * This is an expensive operation (relative to pure Java object creation) because
     * it involves:
     *   - A kernel context switch (from user-space to kernel-space for binder ioctl)
     *   - A memory-mapped shared buffer (ashmem/memfd) for audio data transfer
     * This is why we create it once and reuse it, rather than creating/destroying it
     * on every recognition attempt.
     *
     * @return True if initialization succeeded, false if hardware is unavailable.
     */
    private fun initializeSpeechRecognizer(): Boolean {
        val appContext = getApplication<Application>().applicationContext

        // Safety check: Is a SpeechRecognitionService installed on this device?
        // Some AOSP devices (without Google Play Services) or custom ROMs may lack this.
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            Log.e(TAG, "[HARDWARE] No SpeechRecognitionService found on this device.")
            _uiState.update { SpeechUiState.NoHardwareSupport }
            return false
        }

        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(appContext).also { recognizer ->
            // Register our callback bridge BEFORE starting listening.
            // The listener must be set before any .startListening() call,
            // or the callbacks will be silently dropped.
            recognizer.setRecognitionListener(recognitionListener)
        }

        Log.d(TAG, "[IPC] SpeechRecognizer created. Binder channel to SpeechRecognitionService open.")
        return true
    }

    /**
     * releaseSpeechRecognizer(): Destroys the SpeechRecognizer and nulls the reference.
     *
     * ============================================================================
     * THIS IS THE MOST IMPORTANT MEMORY MANAGEMENT METHOD IN THE APPLICATION.
     * ============================================================================
     *
     * Two-step shutdown process:
     *
     * STEP 1 — .cancel():
     * Cancels the current recognition session immediately without waiting for results.
     * This is equivalent to "abort" — it closes the AudioRecord session, flushing
     * the internal PCM ring buffer and signaling the recognition service to stop
     * processing. This MUST be called before .destroy() if a session is active,
     * otherwise .destroy() may block waiting for the session to conclude naturally.
     *
     * STEP 2 — .destroy():
     * Calls Context.unbindService() on the SpeechRecognitionService Binder connection.
     * This releases:
     *   - The IPC Binder object (proxy object in system_server memory space)
     *   - The shared memory (ashmem) audio transfer buffer
     *   - The native AudioRecord object in libaudioflinger
     *   - The AudioFlinger audio session slot
     *
     * STEP 3 — speechRecognizer = null:
     * Removes the last GC root reference to the SpeechRecognizer Java object.
     * ART's Garbage Collector (Concurrent Copying GC in ART) can now:
     *   1. Identify the object as unreachable during the next GC marking phase.
     *   2. Copy live objects away from it (concurrent copy phase).
     *   3. Reclaim its heap memory pages (freeing them back to the OS buddy allocator).
     *   4. Return those physical LPDDR pages to the kernel's free page pool.
     *
     * NET EFFECT: Our process's RSS (Resident Set Size) decreases, lowering our
     * oom_score, making us less attractive to the OOM Killer in low-memory situations.
     */
    private fun releaseSpeechRecognizer() {
        speechRecognizer?.let { recognizer ->
            try {
                recognizer.cancel()  // Step 1: Abort active session, flush audio buffers.
                recognizer.destroy() // Step 2: Unbind IPC, release native audio resources.
                Log.d(TAG, "[MEMORY] SpeechRecognizer destroyed. Native audio buffers freed. IPC unbound.")
            } catch (e: Exception) {
                // Defensive: SpeechRecognizer.destroy() can occasionally throw
                // IllegalArgumentException on some OEM implementations if the service
                // was never fully bound. Catching broadly prevents a cascade crash.
                Log.e(TAG, "[ERROR] Exception during SpeechRecognizer.destroy(): ${e.message}")
            }
        }
        speechRecognizer = null // Step 3: Remove GC root. Object becomes collectible by ART.
        Log.d(TAG, "[MEMORY] SpeechRecognizer reference nulled. GC eligible for heap reclamation.")
    }

    /**
     * performHapticFeedback(): Drives the device's vibration motor hardware.
     *
     * HARDWARE INTERACTION — VIBRATOR HAL:
     * VibrationEffect translates our timing/amplitude parameters into commands
     * sent to the Vibrator HAL driver (typically a vendor-provided .so library
     * loaded by system_server's vibratorservice). The HAL then:
     *   1. Converts our amplitude (0-255) to a PWM (Pulse Width Modulation) duty cycle.
     *   2. Sends the PWM signal to the LRA driver IC (e.g., DRV2624, AW8624).
     *   3. The driver IC applies voltage to the LRA coil, creating physical vibration.
     *
     * POWER NOTE:
     * Each vibration pulse is a brief current spike. We keep pulses short (<200ms)
     * to minimize battery impact — an important consideration for senior care devices
     * that may run on older, degraded batteries.
     *
     * API HANDLING:
     * VibrationEffect was introduced in API 26. For API 24-25, we fall back to the
     * deprecated long-based Vibrator API, which still drives the hardware correctly.
     */
    private fun performHapticFeedback(pattern: HapticPattern) {
        if (!vibrator.hasVibrator()) {
            Log.w(TAG, "[HARDWARE] No vibration motor detected. Haptic feedback skipped.")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // API 26+: Use VibrationEffect for precise amplitude and timing control.
            val effect: VibrationEffect = when (pattern) {
                HapticPattern.START -> {
                    // Single firm pulse: 150ms at DEFAULT amplitude (~75%).
                    // Firm enough to feel through a phone case. Signals "GO".
                    VibrationEffect.createOneShot(150L, VibrationEffect.DEFAULT_AMPLITUDE)
                }
                HapticPattern.STOP -> {
                    // Double-pulse waveform: [delay=0, on=80ms, off=70ms, on=80ms], no-repeat.
                    // The double pulse is perceptually distinct from the single START pulse.
                    // Signals "DONE — mic is OFF".
                    VibrationEffect.createWaveform(longArrayOf(0, 80, 70, 80), -1)
                }
                HapticPattern.CONFIRM -> {
                    // Short, soft confirmation pulse. Signals "Success — check the screen."
                    VibrationEffect.createOneShot(60L, 80) // amplitude=80/255 (~31%)
                }
            }
            vibrator.vibrate(effect)
        } else {
            // Fallback for API 24-25: Legacy long-based API (deprecated but functional).
            @Suppress("DEPRECATION")
            when (pattern) {
                HapticPattern.START -> vibrator.vibrate(150L)
                HapticPattern.STOP -> vibrator.vibrate(longArrayOf(0, 80, 70, 80), -1)
                HapticPattern.CONFIRM -> vibrator.vibrate(60L)
            }
        }
        Log.d(TAG, "[HARDWARE] Haptic feedback triggered: $pattern")
    }

    // =========================================================================
    // SECTION 6: LIFECYCLE — OOM KILLER FINAL DEFENSE
    // =========================================================================

    /**
     * onCleared(): The ViewModel's terminal lifecycle callback.
     *
     * ============================================================================
     * ANDROID RUNTIME LIFECYCLE — OOM KILLER FINAL DEFENSE
     * ============================================================================
     * Called by the OS (via ViewModelStore) when:
     *   a) The associated Activity is FINISHING (user navigated away, back press).
     *   b) The process is being reclaimed by the OOM Killer.
     *   c) The system calls Activity.finish() programmatically.
     *
     * This is GUARANTEED to be called before the ViewModel instance is GC'd.
     * It is our LAST CHANCE to release hardware resources.
     *
     * WHY THIS IS CRITICAL:
     * If the app reaches onCleared() while SpeechRecognizer is still alive:
     *   - The native AudioRecord buffer continues consuming LPDDR memory.
     *   - The IPC Binder connection remains open in system_server's memory space.
     *   - The microphone hardware remains "locked" — inaccessible to other apps.
     *   - Our process RSS remains elevated, keeping our oom_score high.
     *
     * THE OOM KILLER CALCULUS:
     *   oom_score = (process_RSS_kb * 1000) / total_RAM_kb + oom_score_adj
     * A background app holding open audio sessions will have a higher RSS
     * and thus a higher oom_score, making it MORE likely to be killed.
     * Calling releaseSpeechRecognizer() here is our defense against this.
     */
    override fun onCleared() {
        super.onCleared()
        Log.d(TAG, "[LIFECYCLE] ViewModel.onCleared() — Final cleanup. Releasing all OS resources.")
        releaseSpeechRecognizer()
        // Note: 'vibrator' is a lazy Vibrator — it holds no persistent resources; no cleanup needed.
        Log.i(TAG, "[LIFECYCLE] All hardware resources released. Process RSS minimized. OOM Killer defended.")
    }

    companion object {
        private const val TAG = "SpeechViewModel"
    }
}