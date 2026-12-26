package com.wangzan101.mika.chat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.smart.engine.EngineChatController
import com.wangzan101.mika.smart.engine.EngineUnavailable
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TemporaryChat(onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val colors = MikaTheme.colors
    var prior by remember { mutableStateOf(emptyList<Turn>()) }
    var draft by remember { mutableStateOf("") }
    var current by remember { mutableStateOf("") }
    var response by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(colors.bg).safeDrawingPadding().imePadding().testTag("temporary-chat")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Temporary chat", Modifier.weight(1f), style = MikaType.Title, color = colors.ink)
            TextButton(onClick = onClose) { Text("Close") }
        }
        Text("Temporary chat — cleared when you leave. Text only.",
            Modifier.fillMaxWidth().background(colors.accent.copy(alpha = .16f)).padding(12.dp),
            color = colors.ink, style = MikaType.Caption)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(prior) { turn -> TemporaryTurn(turn.userText, turn.outcome) }
            if (current.isNotEmpty()) item {
                TemporaryTurn(current, response.ifBlank { if (busy) "Working…" else "" })
                error?.let { Text(it, color = colors.warn, style = MikaType.Caption) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), maxLines = 4, label = { Text("Message") })
            TextButton(enabled = !busy && draft.isNotBlank(), onClick = {
                val message = draft.trim()
                draft = ""
                current = message
                response = ""
                error = null
                busy = true
                scope.launch {
                    try {
                        EngineChatController.temporaryReply(context, message, prior) { chunk ->
                            withContext(Dispatchers.Main.immediate) { response += chunk }
                        }
                        prior = prior + Turn(message, response, status = "done")
                        current = ""
                        response = ""
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = (e as? EngineUnavailable)?.message ?: "Engine request failed"
                        if (draft.isBlank()) draft = message
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Send") }
        }
    }
}

@Composable
private fun TemporaryTurn(question: String, reply: String) {
    Text(question, color = MikaTheme.colors.ink, style = MikaType.BodyStrong)
    if (reply.isNotBlank()) Text(reply, color = MikaTheme.colors.ink, style = MikaType.Body)
}
