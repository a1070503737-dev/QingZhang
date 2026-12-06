package com.zhuangxiu.ledger.notification

import com.zhuangxiu.ledger.data.repository.BudgetRepository
import com.zhuangxiu.ledger.data.repository.CategoryRepository
import com.zhuangxiu.ledger.data.repository.ExpenseRepository
import com.zhuangxiu.ledger.data.repository.SettingsRepository
import com.zhuangxiu.ledger.domain.BudgetCalculator
import com.zhuangxiu.ledger.domain.BudgetLevel
import com.zhuangxiu.ledger.util.Dates
import com.zhuangxiu.ledger.util.Money
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 提醒检查：判断哪些待付款快到期、哪些预算需要预警，并发出通知。
 * 由每日后台任务和记账后的即时检查共同调用。
 */
@Singleton
class ReminderChecker @Inject constructor(
    private val expenseRepository: ExpenseRepository,
    private val budgetRepository: BudgetRepository,
    private val categoryRepository: CategoryRepository,
    private val settingsRepository: SettingsRepository,
    private val notifier: Notifier,
    private val dailyRepository: com.zhuangxiu.ledger.data.repository.DailyRepository,
) {
    private val budgetMutex = Mutex()

    /** 检查待付款到期：到期日在“提前天数”以内（含已逾期）且还有余款的账单 */
    suspend fun checkDuePayments() {
        if (!notifier.canNotify()) return
        val settings = settingsRepository.reminderSettings.first()
        if (!settings.paymentReminderEnabled) return
        val today = Dates.today()
        val active = dailyRepository.books.first().filter { !it.archived && it.trackPayments }.map { it.id }.toSet()
        for (item in expenseRepository.listAll()) {
            if (item.expense.bookId !in active) continue
            val due = item.expense.dueDate ?: continue
            if (item.remainingCents <= 0) continue
            val daysLeft = due - today
            if (daysLeft > settings.remindDaysBefore) continue
            val who = item.expense.payee.ifBlank { "${item.stage.name} · ${item.type.name}" }
            val whenText = when {
                daysLeft < 0 -> "已逾期 ${-daysLeft} 天"
                daysLeft == 0L -> "今天到期"
                else -> "还有 $daysLeft 天到期"
            }
            notifier.notifyPaymentDue(
                expenseId = item.expense.id,
                title = "待付款提醒：$who",
                text = "待付 ${Money.format(item.remainingCents)}，$whenText（${Dates.format(due)}）",
            )
        }
    }

    /**
     * 检查预算：用到 80% 预警、超过 100% 提醒。
     * 覆盖所有未归档的装修账本（包括新建的装修账本，不再硬编码旧账本 id=2）。
     * 同一项预算的同一档位只通知一次；无通知权限或发送失败时不标记为已通知，待授权后可正常提醒。
     */
    suspend fun checkBudgets() = budgetMutex.withLock {
        val settings = settingsRepository.reminderSettings.first()
        if (!settings.budgetAlertEnabled) return@withLock
        val activeRenovationBookIds = dailyRepository.books.first()
            .filter { !it.archived && it.kind == com.zhuangxiu.ledger.data.db.BookKind.RENOVATION }
            .map { it.id }
            .toSet()
        if (activeRenovationBookIds.isEmpty()) return@withLock
        val items = BudgetCalculator.budgetItems(
            budgets = budgetRepository.listAll(),
            categories = categoryRepository.observeAll().first(),
            expenses = expenseRepository.listAll().filter { it.expense.bookId in activeRenovationBookIds },
        )
        val notified = settingsRepository.notifiedBudgetKeys()
        val active = HashSet<String>()
        for (item in items) {
            val level = item.usage.level
            if (level != BudgetLevel.WARNING && level != BudgetLevel.OVER) continue
            val key = "${item.categoryId}:${level.name}"
            val warningKey = "${item.categoryId}:${BudgetLevel.WARNING.name}"
            if (key in notified) {
                active += key
                if (level == BudgetLevel.OVER) active += warningKey
                continue
            }
            if (!notifier.canNotify()) {
                // 没有通知权限时不记为已通知；若先前已发过预警档，仅保留原记录，不误标当前或预警档。
                if (level == BudgetLevel.OVER && warningKey in notified) active += warningKey
                continue
            }
            val sent = if (level == BudgetLevel.OVER) {
                notifier.notifyBudget(
                    item.categoryId,
                    title = "${item.name}已超支",
                    text = "预算 ${Money.format(item.usage.budgetCents)}，已花 ${Money.format(item.usage.spentCents)}，" +
                        "超出 ${Money.format(-item.usage.remainingCents)}",
                )
            } else {
                notifier.notifyBudget(
                    item.categoryId,
                    title = "${item.name}已使用 ${item.usage.percent}%",
                    text = "预算 ${Money.format(item.usage.budgetCents)}，还剩 ${Money.format(item.usage.remainingCents)}",
                )
            }
            if (sent) {
                active += key
                // 超支通知发出后把预警档也视为已通知，避免金额回落到 80%~100% 时再弹一次
                if (level == BudgetLevel.OVER) active += warningKey
            } else if (level == BudgetLevel.OVER && warningKey in notified) {
                active += warningKey
            }
        }
        settingsRepository.setNotifiedBudgetKeys(active)
    }
}
