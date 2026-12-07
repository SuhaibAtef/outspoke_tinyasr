package dev.brgr.outspoke.settings.screens

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.brgr.outspoke.R
import dev.brgr.outspoke.audio.AudioCaptureManager
import dev.brgr.outspoke.audio.AudioChunk
import dev.brgr.outspoke.audio.MicrophoneBusyException
import dev.brgr.outspoke.audio.PermissionHelper
import dev.brgr.outspoke.inference.EngineState
import dev.brgr.outspoke.inference.InferenceService
import dev.brgr.outspoke.settings.preferences.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Locale

private const val RECORDING_LIMIT_MS = 5_000L

@Composable
internal fun MicrophoneTestScreen() {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val capture = remember(app) { AudioCaptureManager(app) }
    val preferences = remember(app) { AppPreferences(app) }
    var binder by remember { mutableStateOf<InferenceService.InferenceBinder?>(null) }
    var bindingFailed by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var recording by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<InferenceService.MicrophoneTestResult?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }

    LifecycleStartEffect(app) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                binder = service as? InferenceService.InferenceBinder
                bindingFailed = binder == null
                binder?.reloadIfNeeded()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                binder = null
                bindingFailed = true
                capture.stopCapture()
                job?.cancel()
                job = null
                recording = false
            }

            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        val bound = app.bindService(Intent(app, InferenceService::class.java), connection, Context.BIND_AUTO_CREATE)
        bindingFailed = !bound
        onStopOrDispose {
            capture.stopCapture()
            job?.cancel()
            job = null
            recording = false
            binder = null
            if (bound) app.unbindService(connection)
        }
    }

    val engineState = binder?.getEngineState()?.collectAsStateWithLifecycle()?.value
    fun startTest() {
        val service = binder ?: return
        if (job != null || service.getEngineState().value != EngineState.Ready) return
        result = null
        error = null
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val rawSource = preferences.rawMicCapture.first()
                val vadEnabled = preferences.vadEnabled.first()
                val postprocessingEnabled = preferences.postprocessingEnabled.first()
                val audio = mutableListOf<AudioChunk>()
                val stream = capture.startCapture(vadEnabled = vadEnabled, rawSource = rawSource)
                recording = true
                coroutineScope {
                    val timer = launch {
                        delay(RECORDING_LIMIT_MS)
                        capture.stopCapture()
                    }
                    try {
                        stream.collect { audio.add(it) }
                    } finally {
                        timer.cancel()
                    }
                }
                recording = false
                result = service.transcribeMicrophoneTest(audio, postprocessingEnabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("MicrophoneTest", "Microphone test failed", failure)
                error = when (failure) {
                    is SecurityException -> R.string.mic_test_permission
                    is MicrophoneBusyException -> R.string.mic_test_busy
                    else -> R.string.mic_test_error
                }
            } finally {
                // Lifecycle cleanup clears state itself when it cancels the job.
                if (coroutineContext[Job]?.isCancelled == false) {
                    recording = false
                    job = null
                }
            }
        }
        job?.start()
    }

    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startTest() else error = R.string.mic_test_permission
    }

    @StringRes val status = when {
        recording -> R.string.mic_test_listening
        job != null -> R.string.mic_test_processing
        bindingFailed -> R.string.mic_test_unavailable
        engineState == EngineState.Unloaded -> R.string.mic_test_no_model
        engineState is EngineState.Error -> R.string.mic_test_error
        engineState != EngineState.Ready -> R.string.mic_test_loading
        else -> null
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.mic_test_instruction))
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = recording || (job == null && engineState == EngineState.Ready),
            onClick = {
                when {
                    recording -> capture.stopCapture()
                    PermissionHelper.hasRecordPermission(context) -> startTest()
                    else -> requestPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
        ) {
            Text(stringResource(if (recording) R.string.mic_test_stop else R.string.mic_test_record))
        }
        status?.let { Text(stringResource(it)) }
        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        result?.let { test ->
            Text(stringResource(R.string.mic_test_model, test.modelName))
            if (test.text.isBlank()) {
                Text(stringResource(R.string.mic_test_no_speech))
            } else {
                val language = test.language
                Text(
                    if (language == null) stringResource(R.string.mic_test_language_unavailable)
                    else stringResource(R.string.mic_test_language, languageDisplayName(language))
                )
                Text(stringResource(R.string.mic_test_transcript), style = MaterialTheme.typography.titleMedium)
                SelectionContainer {
                    Text(test.text, style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content))
                }
            }
        }
    }
}

private fun languageDisplayName(tag: String): String {
    val normalized = if (tag == "sr_latn") "sr-Latn" else tag
    val locale = Locale.forLanguageTag(normalized)
    return locale.displayName.takeIf { locale.toLanguageTag().equals(normalized, ignoreCase = true) } ?: tag
}
