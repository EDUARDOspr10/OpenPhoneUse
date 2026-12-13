package com.phoneuse.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object GeminiLiveSession {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordJob: Job? = null
    private var appContext: Context? = null
    private var btScoActive = false
    private var activeCommDevice: AudioDeviceInfo? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    fun saveLiveApiKey(context: Context, key: String) {
        context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("gemini_key", key.trim()).apply()
    }

    fun getLiveApiKey(context: Context): String {
        val saved = context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .getString("gemini_key", "").orEmpty().trim()
        if (saved.length > 10) return saved

        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val fileNames = prefsDir.listFiles()?.map { it.nameWithoutExtension }.orEmpty()
        for (name in fileNames) {
            val plainPrefs = runCatching { context.getSharedPreferences(name, Context.MODE_PRIVATE) }.getOrNull()
            plainPrefs?.all?.values?.forEach { v ->
                val s = v?.toString()?.trim().orEmpty()
                if (s.startsWith("AIza")) return s
            }
        }
        return ""
    }

    fun toggle(context: Context, onPhoneCommand: (String) -> Unit) {
        if (_isConnected.value) {
            stop()
            Toast.makeText(context, "Chamada ao vivo encerrada", Toast.LENGTH_SHORT).show()
        } else {
            start(context, onPhoneCommand)
        }
    }

        @SuppressLint("MissingPermission")
    fun start(context: Context, @Suppress("UNUSED_PARAMETER") onPhoneCommand: (String) -> Unit) {
        stop()
        val ctx = context.applicationContext
        appContext = ctx

        val apiKey = getLiveApiKey(ctx)
        if (apiKey.isBlank()) {
            Toast.makeText(context, "Cole sua chave do Gemini no botão Voz!", Toast.LENGTH_LONG).show()
            return
        }

        enableFullDuplexBluetooth(ctx)
        setupAudioTrack()
        _isConnected.value = true
        Toast.makeText(context, "Conectando voz em tempo real...", Toast.LENGTH_SHORT).show()

        val host = listOf("generativelanguage", "googleapis", "com").joinToString(".")
        val wsUrl = "wss://$host/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupMsg = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", "models/gemini-2.5-flash-native-audio-preview-12-2025")
                        put("generationConfig", JSONObject().apply {
                            put("responseModalities", JSONArray().apply { put("AUDIO") })
                            put("speechConfig", JSONObject().apply {
                                put("voiceConfig", JSONObject().apply {
                                    put("prebuiltVoiceConfig", JSONObject().apply {
                                        put("voiceName", "Aoede")
                                    })
                                })
                            })
                        })
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("text", "Você é a Giovanna, assistente pessoal do Eduardo. Fale de forma natural, calorosa, direta e em português do Brasil. Cumprimente-o rapidamente agora.")
                                })
                            })
                        })
                    })
                }
                ws.send(setupMsg.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(ctx, "Falha na chamada ao vivo: ${t.message}", Toast.LENGTH_LONG).show()
                    stop()
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                CoroutineScope(Dispatchers.Main).launch {
                    if (reason.isNotBlank()) {
                        Toast.makeText(ctx, "Chamada encerrada ($code): $reason", Toast.LENGTH_LONG).show()
                    }
                    stop()
                }
            }
        })
    }

    private fun handleServerJson(raw: String) {
        try {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                CoroutineScope(Dispatchers.Main).launch {
                    appContext?.let { enableFullDuplexBluetooth(it) }
                    delay(450L)
                    activeCommDevice?.let { dev ->
                        runCatching { audioTrack?.preferredDevice = dev }
                    }
                    val greetMsg = JSONObject().apply {
                        put("clientContent", JSONObject().apply {
                            put("turns", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().apply {
                                        put(JSONObject().apply { put("text", "Oi Giovanna, entrei na chamada de voz.") })
                                    })
                                })
                            })
                            put("turnComplete", true)
                        })
                    }
                    webSocket?.send(greetMsg.toString())
                    webSocket?.let { startMicStreaming(it) }
                }
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return
            if (serverContent.optBoolean("interrupted", false)) {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
                return
            }
            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val inlineData = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType")
                val b64 = inlineData.optString("data")
                if (mime.startsWith("audio/pcm") && b64.isNotBlank()) {
                    val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                    audioTrack?.write(pcmBytes, 0, pcmBytes.size)
                }
            }
        } catch (_: Exception) {}
    }

        private fun setupAudioTrack() {
        val minBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply {
                activeCommDevice?.let { runCatching { preferredDevice = it } }
                play()
            }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(ws: WebSocket) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        activeCommDevice?.let { dev ->
            runCatching { audioRecord?.preferredDevice = dev }
        }

        val sessionId = audioRecord?.audioSessionId ?: 0
        if (sessionId != 0) {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }

        audioRecord?.startRecording()
        recordJob = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(2048)
            while (isActive && _isConnected.value) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0) {
                    val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    val chunk = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("mediaChunks", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=16000")
                                    put("data", b64)
                                })
                            })
                        })
                    }
                    ws.send(chunk.toString())
                }
            }
        }
    }

    private fun enableFullDuplexBluetooth(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (btDevice != null) {
                    am.setCommunicationDevice(btDevice)
                    activeCommDevice = btDevice
                    btScoActive = true
                }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    btScoActive = true
                }
            }
        } catch (_: Exception) {}
    }

    private fun disableFullDuplexBluetooth() {
        val ctx = appContext ?: return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else if (btScoActive) {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
        activeCommDevice = null
        btScoActive = false
    }
    fun setCallVolume(context: Context, level: Float) {
        val clamped = level.coerceIn(0.05f, 1.0f)
        runCatching { audioTrack?.setVolume(clamped) }
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val target = (maxVoice * clamped).toInt().coerceIn(1, maxVoice)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
        }
    }
    
    fun stop() {
        _isConnected.value = false
        try { recordJob?.cancel() } catch (_: Exception) {}
        try { echoCanceler?.release(); echoCanceler = null } catch (_: Exception) {}
        try { noiseSuppressor?.release(); noiseSuppressor = null } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { webSocket?.close(1000, "Ended") } catch (_: Exception) {}
        webSocket = null
        disableFullDuplexBluetooth()
    }
}
