package de.mcdax.wristlist

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.wear.input.RemoteInputIntentHelper
import androidx.wear.input.wearableExtender

private const val KEY = "text"

/** The watch's own screens for speaking and typing. [speak] is null on a watch without speech recognition. */
internal class TextInput(val speak: ((prompt: String) -> Unit)?, val type: (label: String) -> Unit)

@Composable
internal fun rememberTextInput(onText: (String) -> Unit): TextInput {
    val context = LocalContext.current
    val done by rememberUpdatedState(onText)
    val spoken = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) done(text.trim())
    }
    val typed = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val text = result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(KEY)?.toString()
        if (!text.isNullOrBlank()) done(text.trim())
    }
    return remember {
        val speech = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        val available = speech.resolveActivity(context.packageManager) != null
        TextInput(
            speak = if (!available) null else { prompt ->
                try {
                    spoken.launch(Intent(speech).putExtra(RecognizerIntent.EXTRA_PROMPT, prompt))
                } catch (e: ActivityNotFoundException) {
                    log("No speech recognition", e)
                }
            },
            type = { label ->
                val input = RemoteInput.Builder(KEY).setLabel(label).wearableExtender {
                    setEmojisAllowed(false)
                    setInputActionType(EditorInfo.IME_ACTION_DONE)
                }.build()
                val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
                RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(input))
                try {
                    typed.launch(intent)
                } catch (e: ActivityNotFoundException) {
                    log("No text input", e)
                }
            },
        )
    }
}
