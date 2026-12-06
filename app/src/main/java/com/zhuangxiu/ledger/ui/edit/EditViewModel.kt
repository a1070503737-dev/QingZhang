package com.zhuangxiu.ledger.ui.edit

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zhuangxiu.ledger.data.db.BookKind
import com.zhuangxiu.ledger.data.db.CategoryEntity
import com.zhuangxiu.ledger.data.db.CategoryKind
import com.zhuangxiu.ledger.data.db.ExpenseEntity
import com.zhuangxiu.ledger.data.db.PayMethod
import com.zhuangxiu.ledger.data.db.PaymentStatus
import com.zhuangxiu.ledger.data.repository.CategoryRepository
import com.zhuangxiu.ledger.data.repository.DailyRepository
import com.zhuangxiu.ledger.data.repository.ExpenseRepository
import com.zhuangxiu.ledger.data.repository.ImageStore
import com.zhuangxiu.ledger.notification.ReminderChecker
import com.zhuangxiu.ledger.util.Dates
import com.zhuangxiu.ledger.util.Money
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** 表单里的一张凭证：id 为 null 表示本次新添加、还没写入数据库 */
data class FormImage(val id: Long?, val fileName: String)

/** 记账 / 编辑表单的状态 */
data class EditUiState(
    val loading: Boolean = true,
    val bookName: String? = null,
    val isNew: Boolean = true,
    /** 总价输入框的文本（元） */
    val amountText: String = "",
    /** 已付金额输入框的文本（元），仅新建且状态为定金/待付尾款时使用 */
    val paidText: String = "",
    /** 编辑已有账单时，现有付款记录的合计 */
    val existingPaidCents: Long = 0,
    val date: Long = Dates.today(),
    val stages: List<CategoryEntity> = emptyList(),
    val types: List<CategoryEntity> = emptyList(),
    val stageId: Long? = null,
    val typeId: Long? = null,
    val payee: String = "",
    val note: String = "",
    val status: PaymentStatus = PaymentStatus.PAID,
    val dueDate: Long? = null,
    val images: List<FormImage> = emptyList(),
    val saving: Boolean = false,
    val missing: Boolean = false,
    /** 保存成功后置为 true，界面据此返回上一页 */
    val saved: Boolean = false,
    /** 需要提示给用户的错误信息 */
    val error: String? = null,
    val trackPayments: Boolean = true,
    val trackPhotos: Boolean = true,
    val payMethod: PayMethod = PayMethod.UNSPECIFIED,
)

@HiltViewModel
class EditViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository,
    private val imageStore: ImageStore,
    private val reminderChecker: ReminderChecker,
    private val dailyRepository: DailyRepository,
) : ViewModel() {

    private val expenseId: Long = savedStateHandle.get<Long>("id") ?: -1L
    private var bookId: Long = savedStateHandle.get<Long>(KEY_DRAFT_BOOK_ID)
        ?: savedStateHandle.get<Long>("bookId")
        ?: 2L

    /** “再记一笔”时作为模板的账单 id，-1 表示没有 */
    private val copyFromId: Long = savedStateHandle.get<Long>("copyFrom") ?: -1L

    private val _uiState = MutableStateFlow(EditUiState(isNew = expenseId <= 0))
    val uiState: StateFlow<EditUiState> = _uiState.asStateFlow()

    /** 编辑时被用户移除的已有凭证，保存时才真正删除 */
    private val removedAttachmentIds = ArrayList<Long>()
    private val committedFiles = HashSet<String>()

    init {
        viewModelScope.launch {
            val stages = categoryRepository.list(CategoryKind.STAGE)
            val types = categoryRepository.list(CategoryKind.TYPE)
            val existing = if (expenseId > 0) expenseRepository.get(expenseId) else null
            if (expenseId > 0 && existing == null) {
                _uiState.update { it.copy(loading = false, missing = true, error = "这笔账单不存在或已被删除") }
                return@launch
            }
            val template = if (existing == null && copyFromId > 0) expenseRepository.get(copyFromId)?.expense else null
            bookId = existing?.expense?.bookId ?: template?.bookId ?: bookId
            savedStateHandle[KEY_DRAFT_BOOK_ID] = bookId
            val book = dailyRepository.book(bookId)
            if (existing == null && (book?.kind != BookKind.RENOVATION || book.archived)) {
                _uiState.update { it.copy(loading = false, missing = true, error = "请选择未归档的装修账本") }
                return@launch
            }
            val base = if (existing == null) {
                // 新建：有模板时沿用模板的阶段、类型、商家（金额、日期、凭证都重新填）；
                // 否则默认选中第一个阶段和类型，方便快速记账
                EditUiState(
                    loading = false,
                    bookName = book?.name,
                    isNew = true,
                    stages = stages,
                    types = types,
                    stageId = template?.stageId?.takeIf { id -> stages.any { it.id == id } } ?: stages.firstOrNull()?.id,
                    typeId = template?.typeId?.takeIf { id -> types.any { it.id == id } } ?: types.firstOrNull()?.id,
                    payee = template?.payee.orEmpty(),
                    trackPayments = book?.trackPayments ?: true,
                    trackPhotos = book?.trackPhotos ?: true,
                )
            } else {
                val e = existing.expense
                EditUiState(
                    loading = false,
                    bookName = book?.name,
                    isNew = false,
                    amountText = Money.toInput(e.totalCents),
                    existingPaidCents = existing.paidCents,
                    date = e.date,
                    stages = stages,
                    types = types,
                    stageId = e.stageId,
                    typeId = e.typeId,
                    payee = e.payee,
                    note = e.note,
                    status = e.status,
                    dueDate = e.dueDate,
                    images = existing.attachments.map { FormImage(it.id, it.fileName) },
                    trackPayments = book?.trackPayments != false || e.status != PaymentStatus.PAID,
                    trackPhotos = book?.trackPhotos != false,
                )
            }

            val hasDraft = savedStateHandle.get<Boolean>(KEY_DRAFT_DIRTY) == true
            val restored = if (!hasDraft) {
                base.copy(saved = savedStateHandle.get<Boolean>(KEY_SAVED) == true)
            } else {
                val persistedRemoved = savedStateHandle.get<LongArray>(KEY_REMOVED_IDS)?.toSet().orEmpty()
                removedAttachmentIds.clear()
                removedAttachmentIds.addAll(persistedRemoved)
                val persistedAdded = savedStateHandle.get<ArrayList<String>>(KEY_ADDED_IMAGES)
                    .orEmpty()
                    .filter { name -> ImageStore.isValidFileName(name) && imageStore.file(name).isFile }
                    .distinct()
                    .map { FormImage(null, it) }
                val retainedExisting = base.images.filter { it.id !in persistedRemoved }
                val restoredStage = savedStateHandle.get<Long>(KEY_STAGE_ID)
                    ?.takeIf { id -> stages.any { it.id == id } }
                    ?: base.stageId
                val restoredType = savedStateHandle.get<Long>(KEY_TYPE_ID)
                    ?.takeIf { id -> types.any { it.id == id } }
                    ?: base.typeId
                val restoredStatus = savedStateHandle.get<String>(KEY_STATUS)
                    ?.let { name -> PaymentStatus.entries.firstOrNull { it.name == name } }
                    ?: base.status
                val restoredPayMethod = savedStateHandle.get<String>(KEY_PAY_METHOD)
                    ?.let { name -> PayMethod.entries.firstOrNull { it.name == name } }
                    ?: base.payMethod
                val restoredDueDate = if (savedStateHandle.get<Boolean>(KEY_HAS_DUE_DATE) == true) {
                    savedStateHandle.get<Long>(KEY_DUE_DATE)
                } else {
                    null
                }
                base.copy(
                    amountText = savedStateHandle.get<String>(KEY_AMOUNT) ?: base.amountText,
                    paidText = savedStateHandle.get<String>(KEY_PAID) ?: base.paidText,
                    date = savedStateHandle.get<Long>(KEY_DATE) ?: base.date,
                    stageId = restoredStage,
                    typeId = restoredType,
                    payee = savedStateHandle.get<String>(KEY_PAYEE) ?: base.payee,
                    note = savedStateHandle.get<String>(KEY_NOTE) ?: base.note,
                    status = restoredStatus,
                    dueDate = restoredDueDate,
                    payMethod = restoredPayMethod,
                    images = retainedExisting + persistedAdded,
                    saved = savedStateHandle.get<Boolean>(KEY_SAVED) == true,
                )
            }
            _uiState.value = restored
        }
    }

    private fun updateDraft(transform: (EditUiState) -> EditUiState) {
        var nextState: EditUiState? = null
        _uiState.update { current ->
            transform(current).also { nextState = it }
        }
        nextState?.let(::persistDraft)
    }

    private fun persistDraft(state: EditUiState) {
        savedStateHandle[KEY_DRAFT_DIRTY] = true
        savedStateHandle[KEY_DRAFT_BOOK_ID] = bookId
        savedStateHandle[KEY_AMOUNT] = state.amountText
        savedStateHandle[KEY_PAID] = state.paidText
        savedStateHandle[KEY_DATE] = state.date
        state.stageId?.let { savedStateHandle[KEY_STAGE_ID] = it } ?: savedStateHandle.remove<Long>(KEY_STAGE_ID)
        state.typeId?.let { savedStateHandle[KEY_TYPE_ID] = it } ?: savedStateHandle.remove<Long>(KEY_TYPE_ID)
        savedStateHandle[KEY_PAYEE] = state.payee
        savedStateHandle[KEY_NOTE] = state.note
        savedStateHandle[KEY_STATUS] = state.status.name
        savedStateHandle[KEY_HAS_DUE_DATE] = state.dueDate != null
        state.dueDate?.let { savedStateHandle[KEY_DUE_DATE] = it } ?: savedStateHandle.remove<Long>(KEY_DUE_DATE)
        savedStateHandle[KEY_PAY_METHOD] = state.payMethod.name
        savedStateHandle[KEY_ADDED_IMAGES] = ArrayList(state.images.filter { it.id == null }.map { it.fileName })
        savedStateHandle[KEY_REMOVED_IDS] = removedAttachmentIds.toLongArray()
    }

    private fun clearDraft() {
        listOf(
            KEY_DRAFT_DIRTY,
            KEY_AMOUNT,
            KEY_PAID,
            KEY_DATE,
            KEY_STAGE_ID,
            KEY_TYPE_ID,
            KEY_PAYEE,
            KEY_NOTE,
            KEY_STATUS,
            KEY_HAS_DUE_DATE,
            KEY_DUE_DATE,
            KEY_PAY_METHOD,
            KEY_ADDED_IMAGES,
            KEY_REMOVED_IDS,
        ).forEach { savedStateHandle.remove<Any>(it) }
    }

    fun updateAmount(change: (String) -> String) =
        updateDraft { it.copy(amountText = Money.sanitizeInput(change(it.amountText))) }

    fun updatePaid(change: (String) -> String) =
        updateDraft { it.copy(paidText = Money.sanitizeInput(change(it.paidText))) }

    fun setDate(date: Long) = updateDraft { it.copy(date = date) }
    fun setStage(id: Long) = updateDraft { it.copy(stageId = id) }
    fun setType(id: Long) = updateDraft { it.copy(typeId = id) }
    fun setPayee(text: String) = updateDraft { it.copy(payee = text.take(40)) }
    fun setNote(text: String) = updateDraft { it.copy(note = text.take(300)) }
    fun setStatus(status: PaymentStatus) = updateDraft { it.copy(status = status) }
    fun setPayMethod(method: PayMethod) = updateDraft { it.copy(payMethod = method) }
    fun setDueDate(date: Long?) = updateDraft { it.copy(dueDate = date) }
    fun clearError() = _uiState.update { it.copy(error = null) }

    /** 拍照时使用的输出文件 */
    fun newImageFile(): File = imageStore.newFile()

    fun imageFile(fileName: String): File = imageStore.file(fileName)

    /** 拍照完成 */
    fun onPhotoTaken(file: File) = updateDraft { it.copy(images = it.images + FormImage(null, file.name)) }

    /** 从相册选图：复制到 App 私有目录 */
    fun onImagesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val names = withContext(Dispatchers.IO) {
                uris.mapNotNull { imageStore.importFromUri(context.contentResolver, it) }
            }
            updateDraft {
                it.copy(
                    images = it.images + names.map { name -> FormImage(null, name) },
                    error = if (names.size < uris.size) "有图片读取失败" else it.error,
                )
            }
        }
    }

    fun removeImage(image: FormImage) {
        if (image.id == null) {
            imageStore.delete(image.fileName)
        } else {
            removedAttachmentIds += image.id
        }
        updateDraft { it.copy(images = it.images - image) }
    }

    fun save() {
        val state = _uiState.value
        if (state.saving || state.saved) return
        val total = Money.parseToCents(state.amountText)
        val stageId = state.stageId
        val typeId = state.typeId
        val needsPaidInput = state.isNew &&
            (state.status == PaymentStatus.DEPOSIT || state.status == PaymentStatus.BALANCE_DUE)
        val paid = if (needsPaidInput) Money.parseToCents(state.paidText) else 0L
        val error = when {
            total == null || total <= 0 -> "请输入有效金额（大于 0，整数最多 9 位）"
            stageId == null || typeId == null -> "请选择装修阶段和费用类型"
            needsPaidInput && (paid == null || paid <= 0) -> "请输入有效的已付金额（整数最多 9 位）"
            needsPaidInput && paid!! >= total -> "已付金额应小于总价；如已付清请选择“已付”"
            else -> null
        }
        if (error != null) {
            _uiState.update { it.copy(error = error) }
            return
        }
        _uiState.update { it.copy(saving = true) }
        viewModelScope.launch {
            val draft = ExpenseEntity(
                id = if (state.isNew) 0 else expenseId,
                totalCents = total!!,
                date = state.date,
                stageId = stageId!!,
                typeId = typeId!!,
                payee = state.payee.trim(),
                note = state.note.trim(),
                status = state.status,
                dueDate = state.dueDate,
                bookId = bookId,
            )
            val newFiles = state.images.filter { it.id == null }.map { it.fileName }
            try {
                if (state.isNew) {
                    expenseRepository.create(draft, paid ?: 0, newFiles, state.payMethod)
                } else {
                    expenseRepository.update(draft, Dates.today(), newFiles, removedAttachmentIds, state.payMethod)
                }
                synchronized(committedFiles) { committedFiles.addAll(newFiles) }
                savedStateHandle[KEY_SAVED] = true
                clearDraft()
                _uiState.update { it.copy(saving = false, saved = true) }
                // 记完账立即检查预算是否需要预警
                runCatching { reminderChecker.checkBudgets() }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _uiState.update { it.copy(saving = false, error = e.message ?: "输入信息无效") }
            } catch (_: Exception) {
                _uiState.update { it.copy(saving = false, error = "保存失败，请重试") }
            }
        }
    }

    /** 没保存就离开时，清理本次新添加但未入库的图片文件 */
    override fun onCleared() {
        val state = _uiState.value
        val committed = synchronized(committedFiles) { committedFiles.toSet() }
        if (!state.saved) {
            state.images
                .filter { it.id == null && it.fileName !in committed }
                .forEach { imageStore.delete(it.fileName) }
        }
    }

    private companion object {
        const val KEY_DRAFT_DIRTY = "edit_draft_dirty"
        const val KEY_DRAFT_BOOK_ID = "edit_draft_book_id"
        const val KEY_AMOUNT = "edit_amount"
        const val KEY_PAID = "edit_paid"
        const val KEY_DATE = "edit_date"
        const val KEY_STAGE_ID = "edit_stage_id"
        const val KEY_TYPE_ID = "edit_type_id"
        const val KEY_PAYEE = "edit_payee"
        const val KEY_NOTE = "edit_note"
        const val KEY_STATUS = "edit_status"
        const val KEY_HAS_DUE_DATE = "edit_has_due_date"
        const val KEY_DUE_DATE = "edit_due_date"
        const val KEY_PAY_METHOD = "edit_pay_method"
        const val KEY_ADDED_IMAGES = "edit_added_images"
        const val KEY_REMOVED_IDS = "edit_removed_ids"
        const val KEY_SAVED = "edit_saved"
    }
}
