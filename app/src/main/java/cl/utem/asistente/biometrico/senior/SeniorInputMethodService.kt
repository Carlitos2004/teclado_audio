package cl.utem.asistente.biometrico.senior

import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

class SeniorInputMethodService : InputMethodService(),
    LifecycleOwner,
    SavedStateRegistryOwner,
    ViewModelStoreOwner {

    private val lifecycleRegistry    = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store                = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private var isListening    by mutableStateOf(false)
    private var statusText     by mutableStateOf("Toca el micrófono para dictar")
    private var lastTranscript by mutableStateOf("")

    private var speechRecognizer: SpeechRecognizer? = null

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onDestroy() {
        releaseSpeechRecognizer()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        return ComposeView(this).also { composeView ->
            composeView.setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool
            )

            // ⚡ EL PARCHE DEFINITIVO PARA EL CRASH ⚡
            // Asignamos los dueños de memoria a la VENTANA RAÍZ (decorView) del sistema.
            val decorView = window?.window?.decorView
            decorView?.setViewTreeLifecycleOwner(this)
            decorView?.setViewTreeViewModelStoreOwner(this)
            decorView?.setViewTreeSavedStateRegistryOwner(this)

            // También lo dejamos en nuestra vista local por seguridad
            composeView.setViewTreeLifecycleOwner(this)
            composeView.setViewTreeViewModelStoreOwner(this)
            composeView.setViewTreeSavedStateRegistryOwner(this)

            composeView.setContent {
                SeniorKeyboardScreen(
                    isListening      = isListening,
                    statusText       = statusText,
                    lastTranscript   = lastTranscript,
                    onMicClick       = { toggleListening() },
                    onDeleteWord     = { deleteLastWord() },
                    onConfirm        = { confirmAndHide() },
                    onSwitchKeyboard = {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showInputMethodPicker()
                    }
                )
            }
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        isListening    = false
        statusText     = "Toca el micrófono para dictar"
        lastTranscript = ""
        initializeSpeechRecognizer()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopListeningIfActive()
        releaseSpeechRecognizer()
        super.onFinishInputView(finishingInput)
    }

    private fun initializeSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText = "⚠ Reconocimiento de voz no disponible en este dispositivo"
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(buildRecognitionListener())
        }
    }

    private fun toggleListening() {
        if (isListening) stopListeningIfActive() else startListening()
    }

    private fun startListening() {
        if (speechRecognizer == null) initializeSpeechRecognizer()
        val recognizer = speechRecognizer ?: return

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        recognizer.startListening(intent)
        isListening = true
        statusText  = "Escuchando... habla ahora 🎤"
    }

    private fun stopListeningIfActive() {
        if (isListening) {
            speechRecognizer?.stopListening()
            isListening = false
            statusText  = "Toca el micrófono para dictar"
        }
    }

    private fun releaseSpeechRecognizer() {
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    private fun buildRecognitionListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { statusText = "¡Listo! Habla ahora..." }
        override fun onBeginningOfSpeech() { statusText = "🎤 Escuchando tu voz..." }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!partial.isNullOrBlank()) statusText = "\"$partial\""
        }
        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            currentInputConnection?.commitText("$text ", 1)
            lastTranscript = text
            statusText     = "✓ Enviado: \"$text\""
            isListening    = false
        }
        override fun onError(error: Int) {
            statusText = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "No entendí. Intenta de nuevo"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Sin voz detectada. Intenta de nuevo"
                SpeechRecognizer.ERROR_NETWORK -> "Sin conexión a internet"
                SpeechRecognizer.ERROR_AUDIO -> "Error con el micrófono"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta permiso RECORD_AUDIO"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Reconocedor ocupado. Espera..."
                SpeechRecognizer.ERROR_CLIENT -> "Error interno. Reiniciando..."
                else -> "Error de reconocimiento (código $error)"
            }
            isListening = false
        }
        override fun onEndOfSpeech() { statusText = "Procesando..." }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun deleteLastWord() {
        val ic = currentInputConnection ?: return
        val textBefore = ic.getTextBeforeCursor(100, 0)?.toString() ?: return
        if (textBefore.isEmpty()) return
        val trimmed = textBefore.trimEnd()
        val lastSpace = trimmed.lastIndexOf(' ')
        val toDelete = if (lastSpace == -1) trimmed.length else textBefore.length - lastSpace - 1
        if (toDelete > 0) ic.deleteSurroundingText(toDelete, 0)
    }

    private fun confirmAndHide() {
        val imeAction = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_DONE
        currentInputConnection?.performEditorAction(imeAction)
        requestHideSelf(0)
    }
}