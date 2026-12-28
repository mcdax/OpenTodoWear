package de.mcdax.opentodowear

import android.app.Activity
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.speech.RecognizerIntent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.input.RemoteInputIntentHelper
import androidx.wear.input.wearableExtender
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

private const val KEY = "text"

/**
 * What can be said or typed, in the language it is understood in: the server knows that of every text, but for an
 * [encrypted] account the watch reads by itself, see [readsHere].
 */
@Composable
internal fun exampleText(@StringRes id: Int, encrypted: Boolean): String {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    if (!encrypted || readsHere(config.locales[0])) return stringResource(id)
    return remember(id, config) { context.createConfigurationContext(Configuration(config).apply { setLocale(Locale.ENGLISH) }).getString(id) }
}

/**
 * The watch's own screens for speaking and typing. [speak] is null on a watch without speech recognition. Android watches
 * without Wear OS have no screen for typing either; there it is the app's [TextDialog].
 */
internal class TextInput(val speak: ((prompt: String) -> Unit)?, val type: (label: String) -> Unit)

/** [trim]: false for a password, which may begin or end with a space. [prose]: false for what no keyboard may correct. */
@Composable
internal fun rememberTextInput(trim: Boolean = true, prose: Boolean = true, onText: (String) -> Unit): TextInput {
    val context = LocalContext.current
    val done by rememberUpdatedState(onText)
    val spoken = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) done(text.trim())
    }
    val typed = rememberLauncherForActivityResult(StartActivityForResult()) { result ->
        val text = result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(KEY)?.toString()
        if (!text.isNullOrBlank()) done(if (trim) text.trim() else text)
    }
    var label by rememberSaveable { mutableStateOf<String?>(null) }
    label?.let { TextDialog(true, { label = null }, title = it, text = "", required = true, trim = trim, prose = prose, onText = done) }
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
            type = { prompt ->
                val input = RemoteInput.Builder(KEY).setLabel(prompt).wearableExtender {
                    setEmojisAllowed(false)
                    setInputActionType(EditorInfo.IME_ACTION_DONE)
                }.build()
                val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
                RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(input))
                try {
                    typed.launch(intent)
                } catch (e: ActivityNotFoundException) {
                    log("No text input", e)
                    label = prompt
                }
            },
        )
    }
}

/**
 * Changes a text that is already there. The watch's own input screen always starts empty, so this one has a field of
 * its own. [required]: an empty text cannot be saved. [trim], [prose]: as for [rememberTextInput].
 */
@Composable
internal fun TextDialog(
    visible: Boolean, onDismiss: () -> Unit, title: String, text: String, required: Boolean,
    trim: Boolean = true, prose: Boolean = true, onText: (String) -> Unit,
) {
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
        val focus = remember { FocusRequester() }
        val view = LocalView.current
        val valid = !required || field.text.isNotBlank()
        fun save() {
            if (!valid) return
            onText(if (trim) field.text.trim() else field.text)
            onDismiss()
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            BasicTextField(
                field, { field = it },
                Modifier.fillMaxWidth().weight(1f, fill = false).focusRequester(focus).semantics { contentDescription = title }
                    .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(LocalLook.current.corners.dp.coerceAtMost(18).dp)).padding(horizontal = 14.dp, vertical = 10.dp),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.tertiary),
                keyboardOptions = KeyboardOptions(
                    capitalization = if (prose) KeyboardCapitalization.Sentences else KeyboardCapitalization.None,
                    autoCorrectEnabled = prose, imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions { save() },
                maxLines = 4,
            )
            CompactButton(onClick = ::save, enabled = valid, shape = cardShape()) { Text(stringResource(R.string.ok)) }
        }
        LaunchedEffect(Unit) {
            view.awaitKeyboardControl()
            focus.requestFocus()
        }
    }
}

/**
 * Android 11 remembers a keyboard that was asked for before the window may control it, and shows it once more after
 * Back has closed it. So wait until the window has that control; the time limit is for a watch that never reports it.
 */
private suspend fun View.awaitKeyboardControl() {
    if (Build.VERSION.SDK_INT != Build.VERSION_CODES.R) return
    val insets = windowInsetsController ?: return
    withTimeoutOrNull(1_000) {
        suspendCancellableCoroutine { waiting ->
            val listener = object : WindowInsetsController.OnControllableInsetsChangedListener {
                override fun onControllableInsetsChanged(controller: WindowInsetsController, typeMask: Int) {
                    if ((typeMask and WindowInsets.Type.ime()) == 0 || !waiting.isActive) return
                    waiting.resume(Unit)
                }
            }
            waiting.invokeOnCancellation { insets.removeOnControllableInsetsChangedListener(listener) }
            insets.addOnControllableInsetsChangedListener(listener)
        }
    }
}
