package com.zhuangxiu.ledger

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.zhuangxiu.ledger.data.db.AppDatabase
import com.zhuangxiu.ledger.data.db.BookKind
import com.zhuangxiu.ledger.data.db.BudgetEntity
import com.zhuangxiu.ledger.data.db.CategoryKind
import com.zhuangxiu.ledger.data.db.DailyCategory
import com.zhuangxiu.ledger.data.db.DailyEntryEntity
import com.zhuangxiu.ledger.data.db.EntryKind
import com.zhuangxiu.ledger.data.db.ExpenseEntity
import com.zhuangxiu.ledger.data.db.PayMethod
import com.zhuangxiu.ledger.data.db.PaymentStatus
import com.zhuangxiu.ledger.data.repository.BackupZip
import com.zhuangxiu.ledger.data.repository.BudgetRepository
import com.zhuangxiu.ledger.data.repository.CategoryRepository
import com.zhuangxiu.ledger.data.repository.DailyRepository
import com.zhuangxiu.ledger.data.repository.DatabaseSafety
import com.zhuangxiu.ledger.data.repository.ExpenseRepository
import com.zhuangxiu.ledger.data.repository.ImageStore
import com.zhuangxiu.ledger.data.repository.SettingsRepository
import com.zhuangxiu.ledger.domain.BudgetCalculator
import com.zhuangxiu.ledger.feedback.stripHiddenHtml
import com.zhuangxiu.ledger.notification.Notifier
import com.zhuangxiu.ledger.notification.ReminderChecker
import com.zhuangxiu.ledger.ui.edit.EditViewModel
import com.zhuangxiu.ledger.ui.edit.resolvePreferredCameraSelector
import com.zhuangxiu.ledger.ui.voice.PcmChunkBuffer
import com.zhuangxiu.ledger.update.VerifiedDownload
import com.zhuangxiu.ledger.util.Money
import com.zhuangxiu.ledger.voice.CloudVoiceConfig
import com.zhuangxiu.ledger.voice.OfflineSpeechModels
import com.zhuangxiu.ledger.voice.SenseVoiceArtifact
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OptimizationRegressionTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope

    @Before
    fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        context.deleteDatabase(AppDatabase.DB_NAME)
        File(context.filesDir, "database_safety").deleteRecursively()
        File(context.filesDir, "receipts").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(AppDatabase.SEED_CALLBACK)
            .allowMainThreadQueries()
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun teardown() = runTest {
        db.close()
        dsScope.coroutineContext[Job]?.cancelAndJoin()
        Dispatchers.resetMain()
    }

    @Test
    fun imageStoreBlocksPathTraversalAndWritesAtomically() {
        val dir = File(context.cacheDir, "img-store-${UUID.randomUUID()}").apply { mkdirs() }
        val outside = File(dir.parentFile, "secret-${UUID.randomUUID()}.txt").apply { writeText("keep") }
        try {
            val store = ImageStore(dir)
            for (bad in listOf("../${outside.name}", "sub/a.jpg", "a\\b.jpg", ".hidden", "", "..")) {
                assertThrows(IllegalArgumentException::class.java) { store.file(bad) }
                store.delete(bad)
            }
            assertTrue(outside.exists())

            val saved = store.importFrom(ByteArrayInputStream(byteArrayOf(9, 8, 7)), "../evil")
            assertTrue(saved.endsWith(".jpg"))
            assertArrayEquals(byteArrayOf(9, 8, 7), store.file(saved).readBytes())

            // Failed stream must not leave temporary or target files behind.
            val failingStream = object : InputStream() {
                private var reads = 0
                override fun read(): Int {
                    if (reads++ == 0) return 42
                    throw IOException("disk interrupted")
                }
            }
            assertThrows(IOException::class.java) { store.importFrom(failingStream, "png") }
            assertEquals(listOf(saved), dir.list()?.toList().orEmpty())
        } finally {
            dir.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun databaseSafetyRollsBackDbAndReceiptsWhenReceiptCopyFails() {
        val dbFile = context.getDatabasePath(AppDatabase.DB_NAME).apply {
            parentFile?.mkdirs()
            writeText("original-db")
        }
        val receiptsDir = File(context.filesDir, "receipts").apply {
            mkdirs()
            File(this, "old.jpg").writeText("original-receipt")
        }
        val badSnapshot = File(context.cacheDir, "bad-snap-${UUID.randomUUID()}").apply {
            mkdirs()
            File(this, BackupZip.DB_ENTRY).apply {
                parentFile?.mkdirs()
                writeText("new-db")
            }
            File(this, BackupZip.RECEIPTS_DIR).apply {
                mkdirs()
                // Hidden dot-file violates ImageStore.isValidFileName and forces staging failure.
                File(this, ".invalid").writeText("bad")
            }
        }
        try {
            assertThrows(IOException::class.java) { DatabaseSafety.replace(context, badSnapshot) }
            assertEquals("original-db", dbFile.readText())
            assertEquals("original-receipt", File(receiptsDir, "old.jpg").readText())
        } finally {
            badSnapshot.deleteRecursively()
        }
    }

    @Test
    fun databaseSafetyWrapFactoryDefersPrepareUntilDatabaseOpen() {
        val dbFile = context.getDatabasePath(AppDatabase.DB_NAME).apply {
            parentFile?.mkdirs()
            writeText("corrupted-before-recovery")
        }
        val snapshot = File(context.cacheDir, "wrap-snap-${UUID.randomUUID()}").apply {
            mkdirs()
            File(this, BackupZip.DB_ENTRY).apply {
                parentFile?.mkdirs()
                writeText("restored-content")
            }
        }
        DatabaseSafety.armRestore(context, snapshot)
        // Building the database with wrapFactory must NOT run recovery synchronously on the caller thread.
        val wrappedDb = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DB_NAME)
            .openHelperFactory(DatabaseSafety.wrapFactory(context, FrameworkSQLiteOpenHelperFactory()))
            .build()
        try {
            assertTrue(File(DatabaseSafety.rollbackDir(context), "pending").exists())
            assertEquals("corrupted-before-recovery", dbFile.readText())
        } finally {
            wrappedDb.close()
            snapshot.deleteRecursively()
            DatabaseSafety.commitRestore(context)
        }
    }

    @Test
    fun reminderCheckerDetectsNewRenovationBookAndDoesNotMarkWithoutPermission() = runTest {
        val dataStoreFile = File(context.cacheDir, "reminder-${UUID.randomUUID()}.preferences_pb")
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = dsScope) { dataStoreFile })
        val imageStore = ImageStore(File(context.cacheDir, "rem-img-${UUID.randomUUID()}"))
        val dailyRepo = DailyRepository(db)
        val expenseRepo = ExpenseRepository(db, imageStore)
        val budgetRepo = BudgetRepository(db)
        val categoryRepo = CategoryRepository(db)
        val notifier = Notifier(context)
        val checker = ReminderChecker(expenseRepo, budgetRepo, categoryRepo, settings, notifier, dailyRepo)

        // Fresh install creates renovation book with id = 3 (not legacy id = 2).
        val newRenovationBookId = dailyRepo.addBook("新房装修", BookKind.RENOVATION)
        assertTrue(newRenovationBookId != 2L)
        val stage = categoryRepo.list(CategoryKind.STAGE).first()
        val type = categoryRepo.list(CategoryKind.TYPE).first()
        budgetRepo.setBudget(BudgetEntity.TOTAL_ID, 10_000_00)
        expenseRepo.create(
            ExpenseEntity(
                totalCents = 12_000_00, // OVER 100%
                date = 20_000L,
                stageId = stage.id,
                typeId = type.id,
                bookId = newRenovationBookId,
            ),
        )

        // Without POST_NOTIFICATIONS permission, neither OVER nor WARNING should be marked notified.
        val appShadow = Shadows.shadowOf(context as Application)
        appShadow.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        checker.checkBudgets()
        assertTrue(settings.notifiedBudgetKeys().isEmpty())

        // Once permission is granted, OVER triggers and marks both OVER and WARNING.
        appShadow.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        checker.checkBudgets()
        val keys = settings.notifiedBudgetKeys()
        assertTrue("${BudgetEntity.TOTAL_ID}:OVER" in keys)
        assertTrue("${BudgetEntity.TOTAL_ID}:WARNING" in keys)
    }

    @Test
    fun offlineSpeechModelsCachesVerificationStampAcrossColdStarts() = runTest {
        val dir = File(context.cacheDir, "speech-cache-${UUID.randomUUID()}").apply { mkdirs() }
        val prefsName = "speech-prefs-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val modelBytes = "fake-sensevoice-model".encodeToByteArray()
        val tokensBytes = "fake-tokens".encodeToByteArray()
        val modelFile = File(dir, "model.int8.onnx").apply { writeBytes(modelBytes) }
        val tokensFile = File(dir, "tokens.txt").apply { writeBytes(tokensBytes) }
        val artifacts = listOf(
            SenseVoiceArtifact("tokens.txt", URI("https://huggingface.co/t"), tokensBytes.size.toLong(), VerifiedDownload.sha256(tokensFile)),
            SenseVoiceArtifact("model.int8.onnx", URI("https://huggingface.co/m"), modelBytes.size.toLong(), VerifiedDownload.sha256(modelFile)),
        )
        prefs.edit().putBoolean("sensevoice", true).commit()

        var hashCalls = 0
        val firstStart = OfflineSpeechModels(dir, prefs, artifacts) { file, ensure ->
            hashCalls++
            VerifiedDownload.sha256(file, ensure)
        }
        assertNotNull(firstStart.withSenseVoice { it.model.name })
        assertEquals(2, hashCalls)

        // Simulate cold start with a fresh OfflineSpeechModels instance backed by the same SharedPreferences.
        val coldStart = OfflineSpeechModels(dir, prefs, artifacts) { file, ensure ->
            hashCalls++
            VerifiedDownload.sha256(file, ensure)
        }
        assertNotNull(coldStart.withSenseVoice { it.model.name })
        assertEquals("Cold start should reuse cached stamp without re-hashing", 2, hashCalls)

        // Modifying lastModified invalidates the stamp and triggers re-hashing.
        modelFile.setLastModified(modelFile.lastModified() + 5_000L)
        val afterChange = OfflineSpeechModels(dir, prefs, artifacts) { file, ensure ->
            hashCalls++
            VerifiedDownload.sha256(file, ensure)
        }
        assertNotNull(afterChange.withSenseVoice { it.model.name })
        assertEquals(4, hashCalls)

        dir.deleteRecursively()
        prefs.edit().clear().commit()
    }

    @Test
    fun pcmChunkBufferGrowsDynamicallyAndRespectsCap() {
        val pcm = PcmChunkBuffer(maxSamples = 10, chunkSamples = 4)
        pcm.append(shortArrayOf(0, 16384, -16384), 3)
        pcm.append(shortArrayOf(32767, -32768, 8192, 0, 0), 5)
        // Remaining capacity is 2; appending 4 more should stop at maxSamples = 10.
        pcm.append(shortArrayOf(16384, -16384, 999, 999), 4)
        assertTrue(pcm.isFull)
        assertEquals(10, pcm.totalSamples)
        val floats = pcm.toFloatArray()
        assertEquals(10, floats.size)
        assertEquals(0f, floats[0], 0.0001f)
        assertEquals(0.5f, floats[1], 0.0001f)
        assertEquals(-0.5f, floats[2], 0.0001f)
        assertEquals(-1f, floats[4], 0.0001f)
        assertEquals(0.5f, floats[8], 0.0001f)
        assertEquals(-0.5f, floats[9], 0.0001f)
    }

    @Test
    fun editViewModelPersistsAndRestoresDraftAcrossProcessDeath() = runTest {
        val dailyRepo = DailyRepository(db)
        val renovationBookId = dailyRepo.addBook("装修草稿测试", BookKind.RENOVATION)
        val imageStore = ImageStore(File(context.cacheDir, "edit-vm-${UUID.randomUUID()}"))
        val expenseRepo = ExpenseRepository(db, imageStore)
        val categoryRepo = CategoryRepository(db)
        val budgetRepo = BudgetRepository(db)
        val dsFile = File(context.cacheDir, "edit-vm-${UUID.randomUUID()}.preferences_pb")
        val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = dsScope) { dsFile })
        val checker = ReminderChecker(expenseRepo, budgetRepo, categoryRepo, settings, Notifier(context), dailyRepo)

        val handle = SavedStateHandle(mapOf("bookId" to renovationBookId))
        val vm = EditViewModel(handle, context, expenseRepo, categoryRepo, imageStore, checker, dailyRepo)
        vm.uiState.first { !it.loading }

        val stages = categoryRepo.list(CategoryKind.STAGE)
        val photo = imageStore.importFrom(ByteArrayInputStream(byteArrayOf(1, 2, 3)), "jpg")
        vm.updateAmount { "8800.50" }
        vm.setStatus(PaymentStatus.DEPOSIT)
        vm.updatePaid { "2000" }
        vm.setStage(stages[2].id)
        vm.setPayee("李师傅")
        vm.setNote("全屋水电定金")
        vm.setDueDate(20_100L)
        vm.setPayMethod(PayMethod.BANK)
        vm.onPhotoTaken(imageStore.file(photo))

        // Simulate process recreation with the same SavedStateHandle (without calling onCleared).
        val restored = EditViewModel(handle, context, expenseRepo, categoryRepo, imageStore, checker, dailyRepo)
        val restoredState = restored.uiState.first { !it.loading }
        assertEquals("8800.50", restoredState.amountText)
        assertEquals("2000", restoredState.paidText)
        assertEquals(PaymentStatus.DEPOSIT, restoredState.status)
        assertEquals(stages[2].id, restoredState.stageId)
        assertEquals("李师傅", restoredState.payee)
        assertEquals("全屋水电定金", restoredState.note)
        assertEquals(20_100L, restoredState.dueDate)
        assertEquals(PayMethod.BANK, restoredState.payMethod)
        assertEquals(listOf(photo), restoredState.images.map { it.fileName })

        restored.save()
        restored.uiState.first { it.saved }
        assertEquals(1, expenseRepo.listAll().size)

        vm.viewModelScope.cancel()
        restored.viewModelScope.cancel()
    }

    @Test
    fun cameraSelectorFallsBackToFrontAndHandlesNoCamera() {
        assertEquals(CameraSelector.DEFAULT_BACK_CAMERA, resolvePreferredCameraSelector(hasBackCamera = true, hasFrontCamera = true))
        assertEquals(CameraSelector.DEFAULT_FRONT_CAMERA, resolvePreferredCameraSelector(hasBackCamera = false, hasFrontCamera = true))
        assertNull(resolvePreferredCameraSelector(hasBackCamera = false, hasFrontCamera = false))
    }

    @Test
    fun dailyRepositoryBatchDuplicateCheckAcrossMultipleDays() = runTest {
        val dailyRepo = DailyRepository(db)
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { dailyRepo.saveReviewed(emptyList(), allowSimilar = false) }
        }
        val day1 = 20_774L
        val day2 = 20_780L
        val firstBatch = listOf(
            DailyEntryEntity("req1:0", 1, 1500, EntryKind.EXPENSE, DailyCategory.FOOD, day1, 720, PayMethod.WECHAT, "午饭"),
            DailyEntryEntity("req1:1", 1, 800, EntryKind.EXPENSE, DailyCategory.TRANSPORT, day2, 540, PayMethod.ALIPAY, "地铁"),
        )
        assertTrue(dailyRepo.saveReviewed(firstBatch, allowSimilar = false))

        // Duplicate on second distinct day should be detected in one batched query.
        val duplicateOnDay2 = listOf(
            DailyEntryEntity("req2:0", 1, 999, EntryKind.EXPENSE, DailyCategory.SHOPPING, day1, 730, PayMethod.CASH, "文具"),
            DailyEntryEntity("req2:1", 1, 800, EntryKind.EXPENSE, DailyCategory.TRANSPORT, day2, 600, PayMethod.WECHAT, "地铁"),
        )
        assertFalse(dailyRepo.saveReviewed(duplicateOnDay2, allowSimilar = false))
        assertEquals(2, db.dailyDao().all().size)
    }

    @Test
    fun moneyFormatHandlesLongMinValueSafely() {
        val formatted = Money.format(Long.MIN_VALUE)
        assertTrue(formatted.startsWith("-¥"))
        assertEquals("-¥92,233,720,368,547,758.08", formatted)
        assertEquals("-92,233,720,368,547,758.08", Money.format(Long.MIN_VALUE, withSymbol = false))
    }

    @Test
    fun budgetUsageAvoidsPercentOverflow() {
        val hugeBudget = 100_000_000_000_000_000L
        val usage = BudgetCalculator.usage(hugeBudget, hugeBudget)
        assertEquals(100, usage.percent)
        val over = BudgetCalculator.usage(hugeBudget, hugeBudget + 10_000_000_000_000_000L)
        assertEquals(110, over.percent)
    }

    @Test
    fun expenseRepositoryGuardsAmountsAttachmentsAndArchivedBooks() = runTest {
        val dailyRepo = DailyRepository(db)
        val bookId = dailyRepo.addBook("装修防护", BookKind.RENOVATION)
        val imageStore = ImageStore(File(context.cacheDir, "exp-guard-${UUID.randomUUID()}"))
        val expenseRepo = ExpenseRepository(db, imageStore)
        val categoryRepo = CategoryRepository(db)
        val stageId = categoryRepo.list(CategoryKind.STAGE).first().id
        val typeId = categoryRepo.list(CategoryKind.TYPE).first().id

        // Reject non-positive amount.
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                expenseRepo.create(ExpenseEntity(totalCents = 0, date = 20_100L, stageId = stageId, typeId = typeId, bookId = bookId))
            }
        }

        val file1 = imageStore.importFrom(ByteArrayInputStream(byteArrayOf(1, 2, 3)), "jpg")
        val id1 = expenseRepo.create(
            ExpenseEntity(totalCents = 5_000, date = 20_100L, stageId = stageId, typeId = typeId, bookId = bookId),
            attachmentFiles = listOf(file1),
        )
        val att1Id = expenseRepo.get(id1)!!.attachments.single().id

        val id2 = expenseRepo.create(
            ExpenseEntity(totalCents = 6_000, date = 20_101L, stageId = stageId, typeId = typeId, bookId = bookId),
        )
        val exp2 = expenseRepo.get(id2)!!.expense
        // Attempt to delete attachment belonging to another expense during update of exp2.
        expenseRepo.update(exp2, settleDate = 20_101L, removedAttachmentIds = listOf(att1Id))
        assertEquals(1, expenseRepo.get(id1)!!.attachments.size)
        assertTrue(imageStore.file(file1).exists())

        // Archive book -> reject mutations on archived renovation book.
        val book = dailyRepo.book(bookId)!!
        dailyRepo.editBook(book.copy(archived = true))
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                expenseRepo.create(ExpenseEntity(totalCents = 1_000, date = 20_102L, stageId = stageId, typeId = typeId, bookId = bookId))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                expenseRepo.update(exp2, settleDate = 20_102L)
            }
        }
    }

    @Test
    fun dailyReviewedBatchPrefixDoesNotMatchSiblingPrefix() = runTest {
        val dailyRepo = DailyRepository(db)
        val day = 20_774L
        val sibling = listOf(DailyEntryEntity("req10:0", 1, 1200, EntryKind.EXPENSE, DailyCategory.FOOD, day, 600, PayMethod.CASH, "A"))
        assertTrue(dailyRepo.saveReviewed(sibling, allowSimilar = false))

        assertTrue(db.dailyDao().reviewedBatch("req1:", "req1;").isEmpty())

        val target = listOf(DailyEntryEntity("req1:0", 1, 2400, EntryKind.EXPENSE, DailyCategory.SHOPPING, day, 610, PayMethod.WECHAT, "B"))
        assertTrue(dailyRepo.saveReviewed(target, allowSimilar = false))
        assertEquals(listOf("req1:0"), db.dailyDao().reviewedBatch("req1:", "req1;").map { it.id })
        assertTrue(dailyRepo.saveReviewed(target, allowSimilar = false))
    }

    @Test
    fun cloudVoiceConfigNormalizesSchemeAndHost() {
        val normalized = CloudVoiceConfig(
            baseUrl = "HTTPS://API.DEEPSEEK.COM/v1/",
            model = "deepseek-chat",
        ).validated()
        assertEquals("https://api.deepseek.com/v1", normalized.baseUrl)
    }

    @Test
    fun feedbackStripHiddenHtmlRemovesScriptsStylesAndComments() {
        val html = "<p>已收到</p><!-- hidden --><script>var a = 'x';</script><style>.h{}</style><p>谢谢</p><script unclosed"
        assertEquals("<p>已收到</p><p>谢谢</p>", stripHiddenHtml(html))
    }
}
