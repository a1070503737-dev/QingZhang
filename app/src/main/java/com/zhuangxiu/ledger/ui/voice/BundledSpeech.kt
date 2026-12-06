package com.zhuangxiu.ledger.ui.voice

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.zhuangxiu.ledger.domain.compactChineseSpeech
import com.zhuangxiu.ledger.voice.OfflineSpeechModels
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val SPEECH_SAMPLE_RATE = 16_000
internal const val MAX_RECORDING_SECONDS = 45
private const val PCM_CHUNK_SAMPLES = SPEECH_SAMPLE_RATE // 按秒动态分块（每块 32 KB），避免预分配 2.88 MB

/** 动态分块 16-bit PCM 缓冲，按实际录音时长按需分配内存，结束时一次性转换为 FloatArray。 */
internal class PcmChunkBuffer(
    private val maxSamples: Int = SPEECH_SAMPLE_RATE * MAX_RECORDING_SECONDS,
    private val chunkSamples: Int = PCM_CHUNK_SAMPLES,
) {
    private val chunks = ArrayList<ShortArray>()
    private var currentChunk: ShortArray? = null
    private var currentOffset = 0
    var totalSamples: Int = 0
        private set

    val remainingCapacity: Int get() = (maxSamples - totalSamples).coerceAtLeast(0)
    val isFull: Boolean get() = totalSamples >= maxSamples

    fun append(source: ShortArray, count: Int) {
        var sourceOffset = 0
        var remaining = minOf(count, remainingCapacity)
        while (remaining > 0) {
            var chunk = currentChunk
            if (chunk == null || currentOffset >= chunk.size) {
                chunk = ShortArray(minOf(chunkSamples, remainingCapacity))
                chunks += chunk
                currentChunk = chunk
                currentOffset = 0
            }
            val writable = minOf(remaining, chunk.size - currentOffset)
            source.copyInto(chunk, destinationOffset = currentOffset, startIndex = sourceOffset, endIndex = sourceOffset + writable)
            currentOffset += writable
            sourceOffset += writable
            remaining -= writable
            totalSamples += writable
        }
    }

    fun toFloatArray(): FloatArray {
        val result = FloatArray(totalSamples)
        var outOffset = 0
        for (index in chunks.indices) {
            val chunk = chunks[index]
            val valid = if (index == chunks.lastIndex) currentOffset else chunk.size
            for (i in 0 until valid) {
                result[outOffset++] = chunk[i] / 32768f
            }
        }
        return result
    }
}

internal object BundledSpeech {
    // 串行化 sherpa-onnx JNI 生命周期，防止快速取消后重启录音导致双实例并发加载或释放冲突。
    private val jniMutex = Mutex()

    suspend fun listen(
        context: Context,
        models: OfflineSpeechModels,
        confirmed: Deferred<Unit>,
        onRecording: () -> Unit,
        onLimitReached: () -> Unit,
        onDecoding: () -> Unit,
        onFallback: (String) -> Unit,
    ): String = coroutineScope {
        val audio = CompletableDeferred<FloatArray>()
        val recognition = async(Dispatchers.Default, start = CoroutineStart.LAZY) {
            jniMutex.withLock {
                currentCoroutineContext().ensureActive()
                val recognizer = createRecognizer(context, models, onFallback)
                try {
                    val samples = audio.await()
                    currentCoroutineContext().ensureActive()
                    decode(recognizer, samples)
                } finally {
                    recognizer.release()
                }
            }
        }
        val samples = withContext(Dispatchers.IO) {
            record(
                confirmed = confirmed,
                onRecording = {
                    onRecording()
                    recognition.start()
                },
                onLimitReached = onLimitReached,
            )
        }
        // The recording limit stops the microphone, but only a release inside the button accepts the audio.
        confirmed.await()
        if (samples.size < SPEECH_SAMPLE_RATE / 5) {
            recognition.cancel()
            return@coroutineScope ""
        }
        withContext(Dispatchers.Main.immediate) { onDecoding() }
        audio.complete(samples)
        recognition.await()
    }

    @SuppressLint("MissingPermission") // HomeVoiceEntry requests RECORD_AUDIO before starting.
    private suspend fun record(
        confirmed: Deferred<Unit>,
        onRecording: () -> Unit,
        onLimitReached: () -> Unit,
    ): FloatArray {
        currentCoroutineContext().ensureActive()
        if (confirmed.isCompleted) return FloatArray(0)

        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SPEECH_SAMPLE_RATE, channel, encoding)
        if (minimum <= 0) throw IOException("设备无法录制所需格式的音频")
        val buffer = ShortArray(1024)
        val pcm = PcmChunkBuffer()
        var reachedLimit = false
        val microphone = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SPEECH_SAMPLE_RATE,
            channel,
            encoding,
            maxOf(minimum, buffer.size * Short.SIZE_BYTES * 2),
        )
        try {
            if (microphone.state != AudioRecord.STATE_INITIALIZED) throw IOException("麦克风初始化失败")
            microphone.startRecording()
            if (microphone.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("麦克风无法录音")
            if (confirmed.isCompleted) return FloatArray(0)
            withContext(Dispatchers.Main.immediate) { onRecording() }
            val deadline = SystemClock.elapsedRealtime() + MAX_RECORDING_SECONDS * 1000L
            while (!confirmed.isCompleted) {
                currentCoroutineContext().ensureActive()
                if (pcm.isFull || SystemClock.elapsedRealtime() >= deadline) {
                    reachedLimit = true
                    break
                }
                val toRead = minOf(buffer.size, pcm.remainingCapacity)
                val count = microphone.read(buffer, 0, toRead)
                if (count < 0) throw IOException("读取麦克风失败")
                if (count > 0) pcm.append(buffer, count)
            }
        } finally {
            try {
                if (microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) microphone.stop()
            } finally {
                microphone.release()
            }
        }
        if (reachedLimit && !confirmed.isCompleted) {
            withContext(Dispatchers.Main.immediate) { onLimitReached() }
        }
        return pcm.toFloatArray()
    }

    private suspend fun createRecognizer(
        context: Context,
        models: OfflineSpeechModels,
        onFallback: (String) -> Unit,
    ): OfflineRecognizer {
        if (models.wantsSenseVoice) {
            if (!hasMemoryForSenseVoice(context)) {
                withContext(Dispatchers.Main.immediate) { onFallback("可用内存较少，本次使用内置模型") }
            } else {
                val recognizer = try {
                    models.withSenseVoice { files ->
                        OfflineRecognizer(assetManager = null, config = OfflineRecognizerConfig(
                            modelConfig = OfflineModelConfig(
                                senseVoice = OfflineSenseVoiceModelConfig(
                                    model = files.model.absolutePath,
                                    language = "auto",
                                    useInverseTextNormalization = true,
                                ),
                                tokens = files.tokens.absolutePath,
                                numThreads = 2,
                            ),
                        ))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    models.invalidateVerification()
                    null
                } catch (_: LinkageError) {
                    null
                }
                if (recognizer != null) return recognizer
                withContext(Dispatchers.Main.immediate) { onFallback("SenseVoice 暂不可用，本次使用内置模型") }
            }
        }
        val config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                zipformerCtc = OfflineZipformerCtcModelConfig(model = "voice/model.int8.onnx"),
                tokens = "voice/tokens.txt",
                numThreads = 2,
            ),
        )
        return OfflineRecognizer(assetManager = context.assets, config = config)
    }

    private fun hasMemoryForSenseVoice(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return true
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        // Long recordings can use over 400 MiB during inference.
        return !info.lowMemory && info.availMem >= 640L * 1024 * 1024
    }

    private fun decode(recognizer: OfflineRecognizer, samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, SPEECH_SAMPLE_RATE)
            recognizer.decode(stream)
            return compactChineseSpeech(recognizer.getResult(stream).text).trim()
        } finally {
            stream.release()
        }
    }
}
