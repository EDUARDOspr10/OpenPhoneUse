package com.phoneuse.app

import android.content.Context
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

object GiovannaSpeaker {
    private val client = OkHttpClient()
    private var mediaPlayer: MediaPlayer? = null
    private var activeSocket: WebSocket? = null

    fun speak(context: Context, rawText: String) {
        val text = rawText
            .replace(Regex("[*#`_~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return

        stop()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val reqId = UUID.randomUUID().toString().replace("-", "")
                val audioBuffer = ByteArrayOutputStream()
                val url = "wss://https://bing.com"

                val request = Request.Builder()
                    .url(url)
                    .addHeader("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0")
                    .build()

                activeSocket = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val configMsg = "Content-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n" +
                            """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                        webSocket.send(configMsg)

                        val safeText = text
                            .replace("&", "&amp;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;")

                        val ssml = "<speak version='1.0' xmlns='http://w3.org' xml:lang='pt-BR'>" +
                            "<voice name='pt-BR-GiovannaNeural'>$safeText</voice></speak>"

                        val ssmlMsg = "X-RequestId:$reqId\r\nContent-Type:application/ssml+xml\r\nPath:ssml\r\n\r\n$ssml"
                        webSocket.send(ssmlMsg)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val data = bytes.toByteArray()
                        val marker = "Path:audio\r\n".toByteArray(Charsets.UTF_8)
                        val idx = indexOf(data, marker)
                        if (idx != -1) {
                            val start = idx + marker.size
                            if (start < data.size) {
                                audioBuffer.write(data, start, data.size - start)
                            }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.contains("Path:turn.end")) {
                            webSocket.close(1000, "done")
                            val mp3Bytes = audioBuffer.toByteArray()
                            if (mp3Bytes.isNotEmpty()) {
                                val tempFile = File(context.cacheDir, "giovanna_reply.mp3")
                                tempFile.writeBytes(mp3Bytes)
                                CoroutineScope(Dispatchers.Main).launch {
                                    playAudio(tempFile)
                                }
                            }
                        }
                    }
                })
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun playAudio(file: File) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stop() {
        try {
            activeSocket?.cancel()
            activeSocket = null
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (_: Exception) {}
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray): Int {
        outer@ for (i in 0..(data.size - pattern.size)) {
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
