package com.zhuangxiu.ledger.ui.voice

import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zhuangxiu.ledger.data.db.BookEntity
import com.zhuangxiu.ledger.data.db.DailyCategory
import com.zhuangxiu.ledger.data.db.EntryKind
import com.zhuangxiu.ledger.data.db.PayMethod
import com.zhuangxiu.ledger.domain.ChineseVoiceParser
import com.zhuangxiu.ledger.domain.EntryDraft
import com.zhuangxiu.ledger.domain.LedgerEntryService
import com.zhuangxiu.ledger.domain.ReceiptDraftParser
import com.zhuangxiu.ledger.domain.parseEntryDate
import com.zhuangxiu.ledger.domain.parseEntryTime
import com.zhuangxiu.ledger.domain.validAmount
import com.zhuangxiu.ledger.voice.CloudVoiceException
import com.zhuangxiu.ledger.voice.CloudVoiceSettings
import com.zhuangxiu.ledger.voice.CloudVoiceClient
import com.zhuangxiu.ledger.voice.OfflineSpeechModels
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal data class VoiceEntryState(
    val text: String = "",
    val drafts: List<EntryDraft> = emptyList(),
    val draftIds: List<Long> = emptyList(),
    val bookName: String? = null,
    val saving: Boolean = false,
    val parsing: Boolean = false,
    val notice: String? = null,
    val confirmSimilar: Boolean = false,
    val complete: Boolean = false,
    val error: String? = null,
    val fromImage: Boolean = false,
) {
    val busy get() = saving || parsing
    val canSave get() = !busy && !complete && bookName != null && drafts.isNotEmpty() && drafts.all {
        it.kind != null && it.category?.kind == it.kind && validAmount(it.amount) &&
            parseEntryDate(it.date) != null && (it.time.isBlank() || parseEntryTime(it.time) != null) &&
            it.note.length <= 1000
    }
}

@HiltViewModel
internal class VoiceEntryViewModel @Inject constructor(
    private val ledger: LedgerEntryService,
    private val saved: SavedStateHandle,
    private val cloudSettings: CloudVoiceSettings,
    private val cloud: CloudVoiceClient,
    private val images: ReceiptImageReader,
    val speechModels: OfflineSpeechModels,
) : ViewModel() {
    private var parseJob: Job? = null
    private var nextDraftId = 1L
    private val initialDrafts = saved.get<ArrayList<Bundle>>("voiceDrafts")?.map(::decodeDraft).orEmpty()
    private val _state = MutableStateFlow(
        VoiceEntryState(
            text = saved.get<String>("voiceText").orEmpty(),
            drafts = initialDrafts,
            draftIds = List(initialDrafts.size) { nextDraftId++ },
            bookName = saved["voiceBookName"],
            complete = saved["voiceComplete"] ?: false,
            fromImage = saved["voiceFromImage"] ?: false,
        ),
    )
    val state = _state.asStateFlow()

    fun open(book: BookEntity, transcription: String = "") {
        if (_state.value.busy) return
        openReview(book, fromImage = false)
        if (transcription.isNotBlank()) {
            text(transcription.take(LedgerEntryService.MAX_TRANSCRIPT))
            parse()
        }
    }

    private fun openReview(book: BookEntity, fromImage: Boolean) {
        dismiss()
        saved["voiceBookId"] = book.id
        saved["voiceBookName"] = book.name
        saved["voiceRequestId"] = UUID.randomUUID().toString()
        saved["voiceFromImage"] = fromImage
        _state.value = VoiceEntryState(bookName = book.name, fromImage = fromImage)
    }

    fun openImage(book: BookEntity, uri: Uri, captured: File? = null) {
        if (_state.value.busy) {
            captured?.delete()
            return
        }
        openReview(book, fromImage = true)
        _state.update { it.copy(parsing = true) }
        parseJob = viewModelScope.launch {
            try {
                val raw = images.read(uri).trim()
                val limit = LedgerEntryService.MAX_TRANSCRIPT
                val text = if (raw.length <= limit) raw else raw.take(limit / 2) + "\n" + raw.takeLast(limit / 2 - 1)
                saved["voiceText"] = text
                showReceipt(text)
                if (raw.length > limit && _state.value.notice == null) {
                    _state.update { it.copy(notice = "已保留小票开头和末尾的文字，请核对金额") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ReceiptImageException) {
                _state.update { it.copy(error = error.message) }
            } catch (_: Exception) {
                _state.update { it.copy(error = "图片账单处理失败，可以修改已识别的文字后再解析") }
            } catch (_: LinkageError) {
                _state.update { it.copy(error = "设备无法加载图片识别组件，可以手动输入小票文字") }
            } finally {
                captured?.delete()
                if (isActive) _state.update { it.copy(parsing = false) }
            }
        }
    }

    private fun showReceipt(text: String) {
        val draft = ReceiptDraftParser.parse(text, LocalDate.now())
        val drafts = listOfNotNull(draft)
        updateDrafts(drafts, freshDraftIds(drafts.size), text)
        when {
            draft == null -> _state.update { it.copy(error = "图片里没有读到文字，可以手动输入") }
            draft.amount.isBlank() -> _state.update { it.copy(notice = "没有识别到明确的实付金额，请核对后填写") }
        }
    }

    fun dismiss() {
        if (_state.value.saving) return
        parseJob?.cancel()
        listOf("voiceBookId", "voiceBookName", "voiceRequestId", "voiceText", "voiceDrafts", "voiceComplete",
            "voiceRecordedMinute", "voiceFromImage").forEach {
            saved.remove<Any>(it)
        }
        _state.value = VoiceEntryState()
    }

    fun text(value: String) {
        if (_state.value.busy) return
        val trimmed = value.take(LedgerEntryService.MAX_TRANSCRIPT)
        saved["voiceText"] = trimmed
        updateDrafts(emptyList(), emptyList(), trimmed)
    }

    fun parse() {
        val state = _state.value
        if (state.busy || state.bookName == null || state.text.isBlank()) return
        if (state.fromImage) {
            showReceipt(state.text)
            return
        }
        val today = LocalDate.now()
        val local = ChineseVoiceParser.parse(state.text, today)
        if (!cloudSettings.status.value.enabled) {
            showParsed(local)
            return
        }
        _state.update { it.copy(parsing = true, error = null, notice = null) }
        parseJob = viewModelScope.launch {
            try {
                val access = withContext(Dispatchers.IO) { cloudSettings.active() }
                if (access == null) showParsed(local)
                else {
                    val result = cloud.parse(access, state.text, today, local)
                    showParsed(result.drafts)
                    _state.update { it.copy(notice = "已由 ${result.modelLabel} 整理，请核对后保存") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                showParsed(local)
                val reason = (error as? CloudVoiceException)?.message ?: "云端整理暂时不可用"
                _state.update { it.copy(notice = "$reason。已切换到本地整理。") }
            } finally {
                if (isActive) _state.update { it.copy(parsing = false) }
            }
        }
    }

    private fun showParsed(parsed: List<EntryDraft>) {
        when {
            parsed.isEmpty() -> {
                updateDrafts(emptyList(), emptyList())
                _state.update { it.copy(error = "未找到可记的账目，请检查转写文字") }
            }
            parsed.size > LedgerEntryService.MAX_DRAFTS -> _state.update { it.copy(error = "一次最多解析 20 笔，请分批输入") }
            else -> updateDrafts(parsed, freshDraftIds(parsed.size))
        }
    }

    fun edit(index: Int, transform: (EntryDraft) -> EntryDraft) {
        val state = _state.value
        if (!state.busy && index in state.drafts.indices) {
            val nextDrafts = state.drafts.mapIndexed { i, draft -> if (i == index) transform(draft) else draft }
            val nextIds = if (state.draftIds.size == state.drafts.size) state.draftIds else freshDraftIds(nextDrafts.size)
            updateDrafts(nextDrafts, nextIds)
        }
    }

    fun remove(index: Int) {
        val state = _state.value
        if (!state.busy && index in state.drafts.indices) {
            val nextDrafts = state.drafts.filterIndexed { i, _ -> i != index }
            val nextIds = if (state.draftIds.size == state.drafts.size) {
                state.draftIds.filterIndexed { i, _ -> i != index }
            } else {
                freshDraftIds(nextDrafts.size)
            }
            updateDrafts(nextDrafts, nextIds)
        }
    }

    fun dismissSimilar() = _state.update { it.copy(confirmSimilar = false) }

    fun save(allowSimilar: Boolean = false) {
        val state = _state.value
        if (!state.canSave) return
        val bookId = saved.get<Long>("voiceBookId") ?: return
        val requestId = saved.get<String>("voiceRequestId") ?: return
        val recordedMinute = saved.get<Int>("voiceRecordedMinute") ?: (LocalTime.now().toSecondOfDay() / 60).also {
            saved["voiceRecordedMinute"] = it
        }
        _state.update { it.copy(saving = true, confirmSimilar = false, error = null) }
        viewModelScope.launch {
            try {
                val committed = ledger.save(bookId, requestId, state.drafts, allowSimilar, recordedMinute)
                if (committed) saved["voiceComplete"] = true
                _state.update { it.copy(complete = committed, confirmSimilar = !committed) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(error = e.message) }
            } catch (_: Exception) {
                _state.update { it.copy(error = "保存失败，请重试") }
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    private fun freshDraftIds(count: Int): List<Long> = List(count) { nextDraftId++ }

    private fun updateDrafts(
        drafts: List<EntryDraft>,
        draftIds: List<Long>,
        text: String = _state.value.text,
    ) {
        saved["voiceDrafts"] = ArrayList(drafts.map { draft ->
            Bundle().apply {
                putString("kind", draft.kind?.name)
                putString("amount", draft.amount)
                putString("date", draft.date)
                putString("category", draft.category?.name)
                putString("note", draft.note)
                putString("payMethod", draft.payMethod.name)
                putString("time", draft.time)
            }
        })
        _state.update {
            it.copy(
                text = text,
                drafts = drafts,
                draftIds = draftIds,
                error = null,
                notice = null,
                confirmSimilar = false,
            )
        }
    }

    private fun decodeDraft(bundle: Bundle) = EntryDraft(
        kind = bundle.getString("kind")?.let { name -> EntryKind.entries.firstOrNull { it.name == name } },
        amount = bundle.getString("amount").orEmpty(),
        date = bundle.getString("date").orEmpty(),
        category = bundle.getString("category")?.let { name -> DailyCategory.entries.firstOrNull { it.name == name } },
        note = bundle.getString("note").orEmpty(),
        payMethod = PayMethod.entries.firstOrNull { it.name == bundle.getString("payMethod") } ?: PayMethod.UNSPECIFIED,
        time = bundle.getString("time").orEmpty(),
    )
}
