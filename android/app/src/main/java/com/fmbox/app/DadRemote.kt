package com.fmbox.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * "Dad remote": turns any Android phone (for example a Redmi 11) into Dad's remote.
 * Same 7 buttons as the hand remote. Tap YouTube / TV = play / next.
 * Hold YouTube / TV and speak Tamil = search. The phone's own Google speech recognizer turns the
 * voice into text, which is sent to the radio over MQTT, so it works from anywhere with internet.
 */
@Composable
fun DadRemoteScreen(box: FmBoxClient, ctx: Context, run: (suspend () -> Unit) -> Unit) {
    val st by box.status.collectAsState()
    val connected by box.connected.collectAsState()
    var listening by remember { mutableStateOf<String?>(null) }   // "yt" / "tv" while listening
    var lastHeard by remember { mutableStateOf("") }
    val recognizer = remember { SpeechRecognizer.createSpeechRecognizer(ctx) }
    DisposableEffect(Unit) { onDispose { recognizer.destroy() } }

    fun startListening(context: String) {
        listening = context
        run { box.command("talk_start") }                     // radio goes quiet so the mic hears only Dad
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle) {
                val text = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                lastHeard = text
                run { box.voice(text, context) }
                listening = null
            }
            override fun onError(error: Int) { lastHeard = ""; run { box.voice("", context) }; listening = null }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ta-IN")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
        })
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            when {
                !connected -> "Connecting…"
                !st.online -> "Radio offline"
                listening != null -> "Listening… speak now / சொல்லுங்கள்"
                else -> st.station ?: "-"
            },
            fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary,
        )
        if (lastHeard.isNotEmpty()) Text("Heard: $lastHeard", fontSize = 14.sp)
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("◀ Prev", Color(0xFF1F5FBF), Modifier.weight(1f)) { run { box.command("prev") } }
            BigKey("Next ▶", Color(0xFF1F5FBF), Modifier.weight(1f)) { run { box.command("next") } }
        }
        Row(Modifier.fillMaxWidth().weight(1.3f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HoldKey("YouTube\nhold & speak", Color(0xFFE02020), Modifier.weight(1f),
                onTap = { run { box.command("youtube_tap") } },
                onHoldStart = { startListening("yt") }, onHoldEnd = { recognizer.stopListening() })
            HoldKey("TV\nhold & speak", Color(0xFFF39C12), Modifier.weight(1f),
                onTap = { run { box.command("tv_tap") } },
                onHoldStart = { startListening("tv") }, onHoldEnd = { recognizer.stopListening() })
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("Vol –", Color(0xFF7F8C8D), Modifier.weight(1f)) { run { box.command("vol_down") } }
            BigKey("Vol +", Color(0xFF7F8C8D), Modifier.weight(1f)) { run { box.command("vol_up") } }
        }
        Row(Modifier.fillMaxWidth().weight(0.8f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("Power", Color(0xFF222222), Modifier.weight(1f)) { run { box.command("power") } }
            BigKey("What's on?", Color(0xFF2E7D32), Modifier.weight(1f)) { run { box.command("what_time") } }
        }
        Row(Modifier.fillMaxWidth().weight(0.8f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("Call\nanswer / cut", Color(0xFF16A085), Modifier.weight(1f)) { run { box.command("call") } }
            BigKey("Bank\nmessages", Color(0xFF8E44AD), Modifier.weight(1f)) { run { box.command("messages") } }
        }
        Row(Modifier.fillMaxWidth().weight(0.8f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("Save this\nvideo", Color(0xFFC0392B), Modifier.weight(1f)) { run { box.command("save") } }
            BigKey("Saved\nvideos", Color(0xFFD35400), Modifier.weight(1f)) { run { box.command("saved") } }
        }
        Row(Modifier.fillMaxWidth().weight(0.8f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BigKey("Today\nஇன்று", Color(0xFF2980B9), Modifier.weight(1f)) { run { box.command("today") } }
        }
    }
}

@Composable
private fun BigKey(label: String, color: Color, modifier: Modifier, onTap: () -> Unit) =
    HoldKey(label, color, modifier, onTap = onTap, onHoldStart = null, onHoldEnd = {})

@Composable
private fun HoldKey(label: String, color: Color, modifier: Modifier, onTap: () -> Unit,
                    onHoldStart: (() -> Unit)?, onHoldEnd: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier.fillMaxHeight().clip(RoundedCornerShape(20.dp))
            .background(if (pressed) color.copy(alpha = 0.6f) else color)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    pressed = true
                    var held = false
                    val job: Job = scope.launch { delay(400); if (onHoldStart != null) { held = true; onHoldStart() } }
                    tryAwaitRelease()
                    job.cancel()
                    pressed = false
                    if (held) onHoldEnd() else onTap()
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}
