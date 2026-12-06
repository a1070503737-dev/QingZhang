package com.zhuangxiu.ledger.voice

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.zhuangxiu.ledger.update.VerifiedDownload
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class SpeechModelOperation { DOWNLOADING, REMOVING }

internal data class SpeechModelState(
    val installed: Boolean,
    val senseVoiceActive: Boolean,
    val bytes: Long,
    val operation: SpeechModelOperation? = null,
    val error: String? = null,
)

internal data class SenseVoiceFiles(val model: File, val tokens: File)

@Singleton
internal class OfflineSpeechModels internal constructor(
    private val directory: File,
    private val preferences: SharedPreferences,
    private val artifacts: List<SenseVoiceArtifact>,
    private val hashFile: (File, () -> Unit) -> String,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        directory = File(context.noBackupFilesDir, "offline-speech/${SenseVoiceSource.DIRECTORY}"),
        preferences = context.getSharedPreferences("offline_speech", Context.MODE_PRIVATE),
        artifacts = SenseVoiceSource.files,
        hashFile = { file, ensureActive -> VerifiedDownload.sha256(file, ensureActive) },
    )

    private val totalBytes = artifacts.sumOf { it.bytes }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val access = Mutex()
    private var task: Job? = null
    @Volatile
    private var verified = false
    private val _state = MutableStateFlow(snapshot())
    val state = _state.asStateFlow()

    val wantsSenseVoice get() = preferences.getBoolean(SENSE_VOICE, false)

    @Synchronized
    fun select(useSenseVoice: Boolean) {
        if (task != null || useSenseVoice && !installed()) return
        preferences.edit { putBoolean(SENSE_VOICE, useSenseVoice) }
        _state.value = snapshot()
    }

    @Synchronized
    fun download() {
        if (task != null || installed()) return
        manage(SpeechModelOperation.DOWNLOADING) { ensureActive ->
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw SpeechModelDownloadException("无法创建模型目录，请检查存储空间")
            }
            val remaining = totalBytes - installedBytes()
            if (directory.usableSpace < remaining + 8 * 1024 * 1024) {
                throw SpeechModelDownloadException("存储空间不足，请释放空间后继续")
            }
            val downloader = SenseVoiceDownload()
            var finished = 0L
            var shown = _state.value.bytes
            artifacts.forEach { file ->
                downloader.fetch(file, directory, ensureActive) { count ->
                    val total = finished + count
                    if (total < shown || total - shown >= 512 * 1024 || total == totalBytes) {
                        _state.value = _state.value.copy(bytes = total)
                        shown = total
                    }
                }
                finished += file.bytes
            }
            ensureActive()
            verified = true
            preferences.edit {
                putBoolean(SENSE_VOICE, true)
                putString(VERIFIED_STAMP, currentStamp())
            }
        }
    }

    @Synchronized
    fun pause() {
        if (_state.value.operation == SpeechModelOperation.DOWNLOADING) task?.cancel()
    }

    @Synchronized
    fun remove() {
        if (task != null) return
        manage(SpeechModelOperation.REMOVING) { ensureActive ->
            preferences.edit {
                putBoolean(SENSE_VOICE, false)
                remove(VERIFIED_STAMP)
            }
            verified = false
            for (file in artifacts.flatMap { listOf(it.target(directory), it.partial(directory)) }) {
                ensureActive()
                if (file.exists() && !file.delete()) throw SpeechModelDownloadException("无法删除模型文件，请重试")
            }
        }
    }

    /** 清除缓存校验戳，供原生加载异常后在下次触发完整 SHA-256 校验。 */
    @Synchronized
    fun invalidateVerification() {
        verified = false
        preferences.edit { remove(VERIFIED_STAMP) }
    }

    /** The files remain available until the native recognizer has opened both. */
    suspend fun <T> withSenseVoice(open: (SenseVoiceFiles) -> T): T? = access.withLock {
        if (!wantsSenseVoice || !installed()) return@withLock null
        val stamp = currentStamp()
        if (!verified && preferences.getString(VERIFIED_STAMP, null) == stamp) {
            verified = true
        }
        if (!verified) {
            val damaged = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                artifacts.firstOrNull {
                    hashFile(it.target(directory), job::ensureActive) != it.sha256
                }
            }
            if (damaged != null) {
                damaged.target(directory).delete()
                preferences.edit {
                    putBoolean(SENSE_VOICE, false)
                    remove(VERIFIED_STAMP)
                }
                synchronized(this) {
                    if (task == null) {
                        _state.value = snapshot(error = "模型文件已损坏，请重新下载")
                    }
                }
                return@withLock null
            }
            verified = true
            preferences.edit { putString(VERIFIED_STAMP, currentStamp()) }
        }
        val modelFile = artifacts.firstOrNull { it.name == SenseVoiceSource.model.name }?.target(directory)
            ?: SenseVoiceSource.model.target(directory)
        val tokensFile = artifacts.firstOrNull { it.name == SenseVoiceSource.tokens.name }?.target(directory)
            ?: SenseVoiceSource.tokens.target(directory)
        open(SenseVoiceFiles(modelFile, tokensFile))
    }

    private fun manage(operation: SpeechModelOperation, block: (() -> Unit) -> Unit) {
        _state.value = snapshot(operation = operation)
        var failure: String? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val context = currentCoroutineContext()
            try {
                access.withLock { block(context::ensureActive) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SpeechModelDownloadException) {
                failure = error.message
            } catch (_: Exception) {
                failure = "操作未完成，请检查网络或存储空间后重试"
            }
        }
        task = job
        job.invokeOnCompletion {
            synchronized(this) {
                task = null
                _state.value = snapshot(error = failure)
            }
        }
        job.start()
    }

    private fun currentStamp(): String = artifacts.joinToString("|") { artifact ->
        val file = artifact.target(directory)
        "${artifact.name}:${file.length()}:${file.lastModified()}:${artifact.sha256}"
    }

    private fun installed() = artifacts.all { it.target(directory).length() == it.bytes }

    private fun installedBytes() = artifacts.sumOf {
        maxOf(it.target(directory).length(), it.partial(directory).length()).coerceAtMost(it.bytes)
    }

    private fun snapshot(operation: SpeechModelOperation? = null, error: String? = null): SpeechModelState {
        val ready = installed()
        return SpeechModelState(ready, ready && wantsSenseVoice, installedBytes(), operation, error)
    }

    private companion object {
        const val SENSE_VOICE = "sensevoice"
        const val VERIFIED_STAMP = "sensevoice_verified_stamp"
    }
}
