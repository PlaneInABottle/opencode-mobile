package ai.opencode.feature.composer

import android.content.Context
import androidx.annotation.Keep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** A single worker owns each native session, including teardown after cancellation. */
@Keep
private object TinyAsr {
    init { System.loadLibrary("tinyasr") }
    external fun open(asr: String, vad: String): Long
    external fun decode(handle: Long, samples: ShortArray?): ByteArray
    external fun close(handle: Long)
}

// Only the two bundled models touch disk. Publish complete files even on concurrent first use.
private fun Context.modelPath(name: String): String {
    val file = File(cacheDir, "tinyasr-c2e03f26-$name")
    if (!file.isFile) {
        val temp = File.createTempFile("tinyasr", null, cacheDir)
        try {
            // Android expands .gz assets at merge time and drops the suffix.
            assets.open("tinyasr/$name").use { source ->
                temp.outputStream().use { source.copyTo(it) }
            }
            check(temp.renameTo(file) || file.isFile)
        } finally {
            temp.delete()
        }
    }
    return file.absolutePath
}

internal class TurkishTranscript {
    private val committed = StringBuilder()
    private var preview = ""

    /** TinyASR commits a prefix, then replaces its open words and tentative tail. */
    fun update(json: String): String {
        for (item in Json.parseToJsonElement(json).jsonArray) {
            val event = item.jsonObject
            fun StringBuilder.appendWords(key: String) {
                for (value in event.getValue(key).jsonArray) {
                    val word = value.jsonObject
                    if (isNotEmpty() && word["join"]?.jsonPrimitive?.content != "true") append(' ')
                    append(word.getValue("text").jsonPrimitive.content)
                }
            }
            when (event.getValue("type").jsonPrimitive.content) {
                "commit" -> {
                    committed.appendWords("words")
                    preview = committed.toString()
                }
                "partial" -> preview = buildString {
                    append(committed)
                    appendWords("open")
                    appendWords("tail")
                }
            }
        }
        return preview
    }
}

internal fun turkishDictation(context: Context): DictationModel {
    var worker: Job? = null
    val chunks = Channel<ShortArray>(256)
    val results = Channel<DictationResult>(Channel.CONFLATED)
    return DictationModel(
        start = { input, format ->
            worker = CoroutineScope(Dispatchers.IO).launch {
                try {
                    val handle = TinyAsr.open(context.modelPath("tr-az.tzf"), context.modelPath("silero_vad.onnx"))
                    check(handle != 0L)
                    try {
                        val transcript = TurkishTranscript()
                        var previous = ""
                        suspend fun decode(samples: ShortArray?) {
                            currentCoroutineContext().ensureActive()
                            val events = TinyAsr.decode(handle, samples)
                            if (events.size == 2) return // []
                            val text = transcript.update(events.decodeToString())
                            if (text != previous) {
                                results.trySend(DictationResult(text, isFinal = false))
                                previous = text
                            }
                        }
                        for (samples in chunks) decode(samples)
                        decode(null)
                    } finally {
                        TinyAsr.close(handle)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    results.close(DictationError.AudioFormatUnavailable())
                } catch (_: LinkageError) {
                    results.close(DictationError.AndroidVersionUnsupported())
                } finally {
                    chunks.cancel()
                    results.close()
                }
            }
            input.connect(BufferConverter(format, DictationAudioFormat(16_000, 1)), object : DictationInputSink {
                override fun yield(samples: ShortArray) {
                    // Never block the microphone thread or silently skip words under load.
                    if (chunks.trySend(samples).isFailure) {
                        results.close(DictationError.AudioFormatUnavailable())
                        worker?.cancel()
                    }
                }
                override fun finish() { chunks.close() }
            })
            results
        },
        finish = { chunks.close(); worker?.join() },
        cancel = { worker?.cancel(); chunks.cancel(); results.cancel() },
    )
}
