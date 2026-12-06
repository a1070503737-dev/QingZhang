package com.zhuangxiu.ledger.ui.importing

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zhuangxiu.ledger.data.db.EntryKind
import com.zhuangxiu.ledger.importing.ImportField
import com.zhuangxiu.ledger.importing.Repeat
import com.zhuangxiu.ledger.ui.components.ConfirmDialog
import com.zhuangxiu.ledger.ui.components.LedgerButton
import com.zhuangxiu.ledger.ui.components.LedgerCard
import com.zhuangxiu.ledger.ui.components.SubPageScaffold
import com.zhuangxiu.ledger.ui.components.SurfaceTone
import com.zhuangxiu.ledger.ui.components.incomeExpenseText
import com.zhuangxiu.ledger.ui.components.ledgerContainer
import com.zhuangxiu.ledger.ui.components.ledgerTextFieldColors
import com.zhuangxiu.ledger.ui.theme.LedgerTheme
import com.zhuangxiu.ledger.util.Money
import java.time.LocalDate

@Composable
fun ImportScreen(onBack: () -> Unit, model: ImportViewModel = hiltViewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    val books by model.books.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) model.open(uris)
    }
    var confirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(state.preview, state.receipt, state.error) {
        if (state.preview != null || state.receipt != null || state.error != null) listState.scrollToItem(0)
    }
    BackHandler(state.busy) { }

    val receipt = state.receipt
    val receiptMonths = remember(receipt) { receipt?.months?.entries?.toList().orEmpty() }
    val receiptTotals = remember(receipt) {
        if (receipt == null) 0L to 0L
        else receipt.months.values.sumOf { it.income } to receipt.months.values.sumOf { it.expense }
    }

    val file = state.file
    val fileChoices = remember(state.files) {
        state.files.mapIndexed { index, source -> index to "${index + 1} · ${source.name}" }
    }
    val sheetChoices = remember(file?.document) {
        file?.document?.sheets?.mapIndexed { i, s -> i to s.name }.orEmpty()
    }
    val targets: List<Pair<Long?, String>> = remember(books) {
        books.map { it.id to it.name } + (null to "新建普通账本")
    }
    val headerChoices = remember(file?.table, file?.header) {
        val current = file ?: return@remember emptyList()
        val table = current.table
        (table.rows.take(100).indices.toList() + current.header).distinct().map { it to "第 ${table.rows[it].number} 行" }
    }
    val columnChoices = remember(file?.table, file?.header) {
        val current = file ?: return@remember emptyList()
        val table = current.table
        val headers = table.rows[current.header].cells
        listOf(null to "未映射") + (0 until table.width).map { i ->
            i to "${i + 1} · ${headers.getOrNull(i)?.takeIf { it.isNotBlank() } ?: "无列名"}"
        }
    }

    val preview = state.preview
    val repeats = remember(preview) { preview?.rows?.filter { it.repeat != Repeat.NONE }.orEmpty() }
    val hasPossibleRepeats = remember(repeats) {
        repeats.any { it.repeat == Repeat.POSSIBLE || it.repeat == Repeat.IN_BATCH }
    }
    val previewDateRange = remember(preview) {
        val rows = preview?.rows ?: return@remember null
        val from = rows.minOfOrNull { it.row.day }
        val to = rows.maxOfOrNull { it.row.day }
        if (from != null && to != null) "${LocalDate.ofEpochDay(from)} 至 ${LocalDate.ofEpochDay(to)}" else null
    }
    val previewTotals = remember(preview) {
        val rows = preview?.rows ?: return@remember 0L to 0L
        rows.filter { it.row.kind == EntryKind.INCOME }.sumOf { it.row.cents } to
            rows.filter { it.row.kind == EntryKind.EXPENSE }.sumOf { it.row.cents }
    }
    val previewCategoryKeys = remember(preview) { preview?.categories?.keys?.toList().orEmpty() }
    val eligible = remember(preview, state.skipPossible) {
        preview?.rows?.filter { it.repeat.included(state.skipPossible) }.orEmpty()
    }
    val eligibleTotals = remember(eligible) {
        eligible.filter { it.row.kind == EntryKind.INCOME }.sumOf { it.row.cents } to
            eligible.filter { it.row.kind == EntryKind.EXPENSE }.sumOf { it.row.cents }
    }

    SubPageScaffold("数据导入", onBack = { if (!state.busy) onBack() }) { padding ->
        LazyColumn(
            padding
                .fillMaxSize()
                .testTag("import-list"),
            state = listState,
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header-card") {
                LedgerCard(Modifier.fillMaxWidth(), containerColor = MaterialTheme.colorScheme.primaryContainer) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("从鲨鱼记账导入", style = MaterialTheme.typography.headlineSmall)
                        Text("可同时选择多个 CSV 或 XLSX 文件，核对预览后一并导入同一个账本。", style = MaterialTheme.typography.bodyMedium)
                        LedgerButton(
                            onClick = { picker.launch(arrayOf("*/*")) },
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("选择 CSV 或 XLSX 文件") }
                    }
                }
            }
            if (state.busy) item(key = "busy-indicator") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            state.error?.let { message ->
                item(key = "error-banner") { Text(message, color = MaterialTheme.colorScheme.error) }
            }
            if (state.duplicateFiles > 0) {
                item(key = "duplicate-files") { Text("已跳过 ${state.duplicateFiles} 个内容完全相同的文件") }
            }
            if (state.fileErrors.isNotEmpty()) {
                item(key = "file-errors-title") { Text("以下文件未加入导入", style = MaterialTheme.typography.titleMedium) }
                itemsIndexed(
                    items = state.fileErrors,
                    key = { index, fileError -> "file-error-$index-${fileError.name}" },
                ) { _, fileError ->
                    Text("${fileError.name} · ${fileError.reason}", color = MaterialTheme.colorScheme.error)
                }
            }
            if (receipt != null) {
                item(key = "receipt-summary") {
                    LedgerCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("导入完成", style = MaterialTheme.typography.titleLarge)
                            Text("已处理 ${state.files.size} 个文件")
                            Text("成功 ${receipt.imported} 笔 · 跳过 ${receipt.skipped} 笔 · 解析失败 ${receipt.failed} 笔")
                            ImportAmounts(receiptTotals.first, receiptTotals.second)
                        }
                    }
                }
                items(
                    items = receiptMonths,
                    key = { (month, _) -> "receipt-month-$month" },
                ) { (month, total) ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .ledgerContainer(RoundedCornerShape(16.dp), SurfaceTone.Flat)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(month.toString(), style = MaterialTheme.typography.labelLarge)
                        ImportAmounts(total.income, total.expense)
                    }
                }
            }
            if (file != null && receipt == null && preview == null) {
                val document = file.document
                val table = file.table
                item(key = "file-config-card") {
                    LedgerCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("已选 ${state.files.size} 个文件", style = MaterialTheme.typography.titleMedium)
                            if (state.files.size > 1) {
                                ImportChoice(
                                    "配置文件",
                                    file.name,
                                    fileChoices,
                                    !state.busy,
                                    model::selectFile,
                                )
                                LedgerButton(onClick = model::removeFile, enabled = !state.busy, prominent = false) {
                                    Text("移除当前文件")
                                }
                            } else {
                                Text(file.name, style = MaterialTheme.typography.bodyMedium)
                            }
                            Text(document.format, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            if (document.sheets.size > 1) {
                                ImportChoice("工作表", table.name, sheetChoices, !state.busy, model::sheet)
                            }
                            ImportChoice(
                                "目标账本",
                                targets.firstOrNull { it.first == state.target }?.second ?: "请选择",
                                targets,
                                !state.busy,
                            ) { id -> model.change { it.copy(target = id) } }
                            if (state.target == null) {
                                OutlinedTextField(
                                    state.newName,
                                    { name -> model.change { it.copy(newName = name.take(20)) } },
                                    Modifier.fillMaxWidth(),
                                    label = { Text("新账本名称") },
                                    singleLine = true,
                                    enabled = !state.busy,
                                    shape = RoundedCornerShape(18.dp),
                                    colors = ledgerTextFieldColors(),
                                )
                            }
                            LedgerButton(
                                onClick = model::preview,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("生成预览") }
                        }
                    }
                }
                item(key = "column-mapping-header") {
                    Text("当前文件的列映射", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    ImportChoice("表头", "第 ${table.rows[file.header].number} 行", headerChoices, !state.busy, model::header)
                }
                items(
                    items = ImportField.entries,
                    key = { field -> "mapping-field-${field.name}" },
                ) { field ->
                    ImportChoice(
                        field.label,
                        columnChoices.firstOrNull { it.first == file.columns[field] }?.second.orEmpty(),
                        columnChoices,
                        !state.busy,
                    ) { col ->
                        model.changeFile { it.copy(columns = if (col == null) it.columns - field else it.columns + (field to col)) }
                    }
                }
                item(key = "signed-amounts-toggle") {
                    ImportCheck("没有收支列时，正数为收入，负数为支出", file.signedAmounts, !state.busy) { checked ->
                        model.changeFile { it.copy(signedAmounts = checked) }
                    }
                }
            }
            if (preview != null && receipt == null) {
                item(key = "preview-summary") {
                    LedgerCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("导入预览", style = MaterialTheme.typography.titleLarge)
                            Text("合计 ${state.files.size} 个文件")
                            LedgerButton(onClick = { model.change { it } }, enabled = !state.busy, prominent = false) {
                                Text("返回调整文件")
                            }
                            Text("共 ${preview.rows.size + preview.issues.size} 笔 · 可解析 ${preview.rows.size} 笔 · 无法解析 ${preview.issues.size} 笔")
                            previewDateRange?.let { Text(it) }
                            ImportAmounts(previewTotals.first, previewTotals.second)
                            Text("疑似重复 ${repeats.size} 笔。已导入过的行自动跳过，文件内的相同明细单独保留。")
                            if (hasPossibleRepeats) {
                                ImportCheck("跳过与历史或本次其他文件匹配的行", state.skipPossible, !state.busy) { checked ->
                                    model.options { it.copy(skipPossible = checked) }
                                }
                            }
                            if (preview.issues.isNotEmpty()) {
                                ImportCheck("跳过无法解析的行，仅写入有效记录", state.skipInvalid, !state.busy) { checked ->
                                    model.options { it.copy(skipInvalid = checked) }
                                }
                            }
                        }
                    }
                }
                if (previewCategoryKeys.isNotEmpty()) {
                    item(key = "category-mapping-title") { Text("分类映射", style = MaterialTheme.typography.titleMedium) }
                }
                items(
                    items = previewCategoryKeys,
                    key = { key -> "cat-map-${key.kind.name}-${if (key.original == null) "null" else "val:${key.original}"}" },
                ) { key ->
                    val original = key.original
                    val default = preview.categories.getValue(key)
                    val available = preview.existingCategories.getValue(key.kind)
                    val options = remember(key, default, available) {
                        (listOf(default) + available).distinct().map { name ->
                            name to if (name == default && name !in available && original != null) "创建「$name」" else name
                        }
                    }
                    ImportChoice(
                        "${key.kind.label} · ${original ?: "未指定"}",
                        state.categories[key] ?: default,
                        options,
                        !state.busy,
                    ) { name -> model.options { it.copy(categories = it.categories + (key to name)) } }
                }
                if (repeats.isNotEmpty()) {
                    item(key = "repeats-title") { Text("重复明细", style = MaterialTheme.typography.titleMedium) }
                }
                itemsIndexed(
                    items = repeats,
                    key = { index, item -> "repeat-$index-${item.id}" },
                ) { _, item ->
                    val row = item.row
                    val source = item.fileName?.let { "$it · " }.orEmpty()
                    val amountColor = LedgerTheme.extra.transaction(row.kind == EntryKind.INCOME)
                    Text(buildAnnotatedString {
                        append("${source}第 ${row.number} 行 · ${LocalDate.ofEpochDay(row.day)} · ${row.category ?: "未指定"} · ")
                        withStyle(SpanStyle(color = amountColor)) { append("${row.kind.label} ${Money.format(row.cents)}") }
                        append(" · ${item.repeat.label}")
                    })
                }
                if (preview.issues.isNotEmpty()) {
                    item(key = "issues-title") { Text("无法解析的记录", style = MaterialTheme.typography.titleMedium) }
                }
                itemsIndexed(
                    items = preview.issues,
                    key = { index, problem -> "issue-$index-${problem.fileName.orEmpty()}-${problem.number}" },
                ) { _, problem ->
                    val source = problem.fileName?.let { "$it · " }.orEmpty()
                    Text("${source}第 ${problem.number} 行 · ${problem.reason}", color = MaterialTheme.colorScheme.error)
                }
                item(key = "commit-card") {
                    LedgerCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("本次将写入 ${eligible.size} 笔", style = MaterialTheme.typography.titleMedium)
                            ImportAmounts(eligibleTotals.first, eligibleTotals.second)
                            LedgerButton(
                                onClick = { confirm = true },
                                enabled = !state.busy &&
                                    (preview.rows.isNotEmpty() || preview.issues.isNotEmpty()) &&
                                    (preview.issues.isEmpty() || state.skipInvalid),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("确认导入") }
                        }
                    }
                }
            }
        }
    }
    if (confirm) {
        ConfirmDialog(
            "合并到目标账本？",
            "将 ${state.files.size} 个可读取文件中的有效记录一并写入目标账本，已有账单会保留。",
            "导入",
            onConfirm = {
                confirm = false
                model.commit()
            },
            onDismiss = { confirm = false },
        )
    }
}

@Composable
private fun ImportAmounts(income: Long, expense: Long) {
    Text(incomeExpenseText(income, expense))
}

@Composable
private fun ImportCheck(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange, enabled = enabled)
        Text(label)
    }
}

@Composable
private fun <T> ImportChoice(
    label: String,
    value: String,
    options: List<Pair<T, String>>,
    enabled: Boolean,
    select: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        LedgerButton(
            onClick = { open = true },
            modifier = Modifier.fillMaxWidth(),
            prominent = false,
            enabled = enabled && options.isNotEmpty(),
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text("$label · $value", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
            Text("▾", color = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 360.dp),
            shape = RoundedCornerShape(22.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            options.forEach { (key, title) ->
                DropdownMenuItem(
                    text = { Text(title) },
                    onClick = {
                        open = false
                        select(key)
                    },
                )
            }
        }
    }
}
