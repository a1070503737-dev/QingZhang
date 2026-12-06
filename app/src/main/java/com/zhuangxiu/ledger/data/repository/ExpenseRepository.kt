package com.zhuangxiu.ledger.data.repository

import androidx.room.withTransaction
import com.zhuangxiu.ledger.data.db.AppDatabase
import com.zhuangxiu.ledger.data.db.AttachmentEntity
import com.zhuangxiu.ledger.data.db.AttachmentWithExpense
import com.zhuangxiu.ledger.data.db.BookKind
import com.zhuangxiu.ledger.data.db.CategoryKind
import com.zhuangxiu.ledger.data.db.ExpenseEntity
import com.zhuangxiu.ledger.data.db.ExpenseWithDetails
import com.zhuangxiu.ledger.data.db.PayMethod
import com.zhuangxiu.ledger.data.db.PaymentEntity
import com.zhuangxiu.ledger.data.db.PaymentStatus
import com.zhuangxiu.ledger.domain.PaymentLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 账单仓库：账单、付款记录、凭证的增删改查。
 * 付款状态始终由“总价 + 付款记录”推导，保证数据一致。
 */
@Singleton
class ExpenseRepository @Inject constructor(
    private val db: AppDatabase,
    private val imageStore: ImageStore,
) {
    private val dao = db.expenseDao()

    fun observeAll(): Flow<List<ExpenseWithDetails>> = dao.observeAll()

    fun observe(id: Long): Flow<ExpenseWithDetails?> = dao.observeById(id)

    fun observeAllAttachments(): Flow<List<AttachmentWithExpense>> = dao.observeAllAttachments()

    suspend fun get(id: Long): ExpenseWithDetails? = dao.getById(id)

    suspend fun listAll(): List<ExpenseWithDetails> = dao.listAll()

    /**
     * 新建账单。
     * @param draft 用户填写的账单，其中 status 是用户选择的状态
     * @param inputPaidCents 选择“定金/待付尾款”时填写的已付金额
     * @param attachmentFiles 已保存到私有目录的凭证文件名
     * @return 新账单的 id
     */
    suspend fun create(
        draft: ExpenseEntity,
        inputPaidCents: Long = 0,
        attachmentFiles: List<String> = emptyList(),
        payMethod: PayMethod = PayMethod.UNSPECIFIED,
    ): Long = db.withTransaction {
        validateExpense(draft)
        requireActiveRenovationBook(draft.bookId)
        validateCategories(draft.stageId, draft.typeId)
        attachmentFiles.forEach { require(ImageStore.isValidFileName(it)) { "非法的凭证文件名" } }
        val paid = PaymentLogic.initialPaid(draft.status, draft.totalCents, inputPaidCents)
        val status = PaymentLogic.resolveStatus(draft.status, draft.totalCents, paid)
        val id = dao.insertExpense(
            draft.copy(
                id = 0,
                status = status,
                // 已付清的账单不需要到期日
                dueDate = if (status == PaymentStatus.PAID) null else draft.dueDate,
            ),
        )
        if (paid > 0) {
            val note = if (status == PaymentStatus.DEPOSIT) "定金" else ""
            dao.insertPayment(PaymentEntity(expenseId = id, amountCents = paid, date = draft.date, note = note, payMethod = payMethod))
        }
        attachmentFiles.forEach { dao.insertAttachment(AttachmentEntity(expenseId = id, fileName = it)) }
        id
    }

    /**
     * 修改账单。
     * - 用户把状态改成“已付”而付款记录不足时，自动补一笔结清付款
     * - 其他情况按现有付款记录重新推导状态
     * @param settleDate 自动结清付款的日期（epochDay）
     */
    suspend fun update(
        expense: ExpenseEntity,
        settleDate: Long,
        addedFiles: List<String> = emptyList(),
        removedAttachmentIds: List<Long> = emptyList(),
        payMethod: PayMethod = PayMethod.UNSPECIFIED,
    ) {
        val removedFiles = ArrayList<String>()
        db.withTransaction {
            val current = dao.getById(expense.id) ?: return@withTransaction
            require(expense.bookId == current.expense.bookId) { "不能修改账单所属账本" }
            requireActiveRenovationBook(current.expense.bookId)
            validateExpense(expense)
            require(LocalDate.ofEpochDay(settleDate).year in 1..9999) { "结清日期超出有效范围" }
            validateCategories(expense.stageId, expense.typeId)
            addedFiles.forEach { require(ImageStore.isValidFileName(it)) { "非法的凭证文件名" } }
            var paid = current.paidCents
            require(expense.totalCents >= paid) { "账单总价不能低于已付金额" }
            if (expense.status == PaymentStatus.PAID && paid < expense.totalCents) {
                dao.insertPayment(
                    PaymentEntity(
                        expenseId = expense.id,
                        amountCents = expense.totalCents - paid,
                        date = settleDate,
                        note = "结清",
                        payMethod = payMethod,
                    ),
                )
                paid = expense.totalCents
            }
            val status = PaymentLogic.resolveStatus(expense.status, expense.totalCents, paid)
            dao.updateExpense(
                expense.copy(
                    bookId = current.expense.bookId,
                    status = status,
                    dueDate = if (status == PaymentStatus.PAID) null else expense.dueDate,
                    createdAt = current.expense.createdAt,
                ),
            )
            addedFiles.forEach { dao.insertAttachment(AttachmentEntity(expenseId = expense.id, fileName = it)) }
            removedAttachmentIds.distinct().forEach { attachmentId ->
                val attachment = dao.getAttachment(attachmentId)
                if (attachment != null && attachment.expenseId == expense.id) {
                    removedFiles += attachment.fileName
                    dao.deleteAttachment(attachmentId)
                }
            }
        }
        // 事务成功后再在 IO 线程删文件，避免数据库回滚后图片丢失或阻塞主线程
        if (removedFiles.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                removedFiles.forEach(imageStore::delete)
            }
        }
    }

    /** 删除账单，同时删除它的付款记录（级联）和凭证图片文件 */
    suspend fun delete(id: Long) {
        val files = db.withTransaction {
            val existing = dao.getById(id) ?: return@withTransaction emptyList()
            requireActiveRenovationBook(existing.expense.bookId)
            val attachments = existing.attachments.map { it.fileName }
            dao.deleteExpense(id)
            attachments
        }
        // 事务成功后再在 IO 线程删文件，避免数据库回滚后图片丢失或阻塞主线程
        if (files.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                files.forEach(imageStore::delete)
            }
        }
    }

    /**
     * 登记一次付款（分期付款），并自动更新付款状态。
     * 付款金额超过剩余金额时按剩余金额记录。
     * @return 实际登记的金额；账单不存在或已付清时返回 0
     */
    suspend fun addPayment(expenseId: Long, amountCents: Long, date: Long, note: String = "", payMethod: PayMethod = PayMethod.UNSPECIFIED): Long =
        db.withTransaction {
            require(LocalDate.ofEpochDay(date).year in 1..9999) { "付款日期超出有效范围" }
            val current = dao.getById(expenseId) ?: return@withTransaction 0L
            requireActiveRenovationBook(current.expense.bookId)
            val amount = amountCents.coerceAtMost(current.remainingCents)
            if (amount <= 0) return@withTransaction 0L
            dao.insertPayment(PaymentEntity(expenseId = expenseId, amountCents = amount, date = date, note = note, payMethod = payMethod))
            refreshStatus(expenseId)
            amount
        }

    /** 按事务内最新余额结清，不把列表中的旧账单字段写回数据库。 */
    suspend fun settle(expenseId: Long, date: Long): Long =
        addPayment(expenseId, Long.MAX_VALUE, date, note = "结清")

    /** 删除一条付款记录，并重新推导付款状态 */
    suspend fun deletePayment(payment: PaymentEntity) = db.withTransaction {
        val current = dao.getById(payment.expenseId) ?: return@withTransaction
        requireActiveRenovationBook(current.expense.bookId)
        dao.deletePayment(payment.id)
        refreshStatus(payment.expenseId)
    }

    /** 删除一张凭证（数据库记录 + 图片文件） */
    suspend fun deleteAttachment(attachmentId: Long) {
        val fileName = db.withTransaction {
            val attachment = dao.getAttachment(attachmentId) ?: return@withTransaction null
            val current = dao.getById(attachment.expenseId) ?: return@withTransaction null
            requireActiveRenovationBook(current.expense.bookId)
            dao.deleteAttachment(attachmentId)
            attachment.fileName
        } ?: return
        withContext(Dispatchers.IO) {
            imageStore.delete(fileName)
        }
    }

    private suspend fun requireActiveRenovationBook(bookId: Long) {
        val book = db.dailyDao().book(bookId)
        if (book != null) {
            require(book.kind == BookKind.RENOVATION && !book.archived) { "请先恢复已归档的装修账本" }
        }
    }

    private suspend fun validateCategories(stageId: Long, typeId: Long) {
        val stage = db.categoryDao().getById(stageId)
        val type = db.categoryDao().getById(typeId)
        require(stage != null && stage.kind == CategoryKind.STAGE) { "装修阶段不存在" }
        require(type != null && type.kind == CategoryKind.TYPE) { "费用类型不存在" }
    }

    private fun validateExpense(expense: ExpenseEntity) {
        require(expense.totalCents in 1..99_999_999_999L) { "请输入大于 0 且不超过 999,999,999.99 的金额" }
        require(LocalDate.ofEpochDay(expense.date).year in 1..9999) { "账单日期超出有效范围" }
        expense.dueDate?.let { require(LocalDate.ofEpochDay(it).year in 1..9999) { "到期日超出有效范围" } }
        require(expense.payee.length <= 40 && expense.note.length <= 300) { "商家或备注字数超出限制" }
    }

    /** 付款记录变化后，按最新的已付金额更新账单状态 */
    private suspend fun refreshStatus(expenseId: Long) {
        val current = dao.getById(expenseId) ?: return
        val status = PaymentLogic.resolveStatus(current.expense.status, current.expense.totalCents, current.paidCents)
        dao.updateExpense(
            current.expense.copy(
                status = status,
                dueDate = if (status == PaymentStatus.PAID) null else current.expense.dueDate,
            ),
        )
    }
}
