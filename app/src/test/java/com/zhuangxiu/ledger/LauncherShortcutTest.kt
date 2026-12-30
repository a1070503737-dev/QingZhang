package com.zhuangxiu.ledger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.ui.test.*
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.xmlpull.v1.XmlPullParser
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = LedgerApp::class, sdk = [35], qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherShortcutTest {
    @get:Rule val compose = androidx.compose.ui.test.junit4.v2.createEmptyComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun intent(shortcut: LedgerShortcut) =
        Intent(context, MainActivity::class.java).setAction(shortcut.action)

    private fun openShortcut(scenario: ActivityScenario<MainActivity>, shortcut: LedgerShortcut) {
        scenario.onActivity {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, intent(shortcut))
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitDescription(description: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun launcherIconRendersBlueNotebookAndGoldCoinAndSupportsTheming() {
        val icon = context.getDrawable(context.applicationInfo.icon) as AdaptiveIconDrawable
        requireNotNull(icon.monochrome)
        val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, bitmap.width, bitmap.height)
        icon.draw(Canvas(bitmap))
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue(pixels.any { Color.blue(it) - Color.red(it) > 40 && Color.alpha(it) == 255 })
        assertTrue(pixels.any { Color.red(it) > 230 && Color.green(it) > 160 && Color.blue(it) < 155 })
        val preview = File("build/reports/ui/qingzhang-launcher-icon.png")
        preview.parentFile?.mkdirs()
        preview.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun declaredShortcutsForwardToExistingTaskWithoutClearTask() {
        val main = ComponentName(context, MainActivity::class.java)
        val actions = mutableListOf<String>()
        val android = "http://schemas.android.com/apk/res/android"
        context.resources.getXml(R.xml.shortcuts).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.START_TAG && xml.name == "intent") {
                    assertEquals(context.packageName, xml.getAttributeValue(android, "targetPackage"))
                    assertEquals(LauncherShortcutActivity::class.java.name, xml.getAttributeValue(android, "targetClass"))
                    actions += requireNotNull(xml.getAttributeValue(android, "action"))
                }
            }
        }
        assertEquals(LedgerShortcut.entries.map { it.action }, actions)
        assertEquals(LedgerShortcut.NEW_EXPENSE, LedgerShortcut.fromAction(LedgerShortcut.LEGACY_NEW_ENTRY_ACTION))
        for (action in actions) {
            val entry = Intent(context, LauncherShortcutActivity::class.java).setAction(action)
            val forwarder = Robolectric.buildActivity(LauncherShortcutActivity::class.java, entry).create().get()
            val forwarded = Shadows.shadowOf(forwarder).nextStartedActivity
            assertEquals(main, forwarded.component)
            assertEquals(action, forwarded.action)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP, forwarded.flags)
            assertTrue(forwarder.isFinishing)
        }
        val legacyEntry = Intent(context, LauncherShortcutActivity::class.java).setAction(LedgerShortcut.LEGACY_NEW_ENTRY_ACTION)
        val legacyForwarder = Robolectric.buildActivity(LauncherShortcutActivity::class.java, legacyEntry).create().get()
        assertEquals(LedgerShortcut.NEW_EXPENSE.action, Shadows.shadowOf(legacyForwarder).nextStartedActivity.action)
    }

    @Test fun expenseShortcutOpensFromColdStartReusesDraftAndSwitchesToIncome() {
        ActivityScenario.launch<MainActivity>(intent(LedgerShortcut.NEW_EXPENSE)).use { scenario ->
            awaitDescription("日常记账金额")
            compose.onNodeWithContentDescription("保存日常账目").assertTextContains("保存支出")
            compose.onNodeWithContentDescription("数字键7", useUnmergedTree = true).performClick()
            openShortcut(scenario, LedgerShortcut.NEW_EXPENSE)
            compose.onNodeWithContentDescription("日常记账金额").assertTextContains("7")
            compose.onNodeWithContentDescription("保存日常账目").assertTextContains("保存支出")
            openShortcut(scenario, LedgerShortcut.NEW_INCOME)
            awaitText("保存收入")
            compose.onNodeWithContentDescription("日常记账金额").assertTextContains("7")
            compose.onNodeWithText("工资").assertIsDisplayed()
            compose.onNodeWithContentDescription("返回").performClick()
            awaitText("记一笔")
            compose.onNodeWithContentDescription("日常记账金额").assertDoesNotExist()
        }
    }

    @Test fun incomeShortcutOpensIncomeEntryFromColdStart() {
        ActivityScenario.launch<MainActivity>(intent(LedgerShortcut.NEW_INCOME)).use {
            awaitDescription("日常记账金额")
            compose.onNodeWithContentDescription("保存日常账目").assertTextContains("保存收入")
            compose.onNodeWithText("工资").assertIsDisplayed()
        }
    }

    @Test fun statisticsOpensOverDraftAndAllBooksShortcutPromptsForTarget() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitText("生活账本")
            compose.onNodeWithContentDescription("切换账本").performClick()
            compose.onNodeWithText("全部账本").performClick()
            awaitText("全部账本")
            openShortcut(scenario, LedgerShortcut.NEW_EXPENSE)
            awaitText("记到哪个账本？")
            compose.onNodeWithText("生活账本").performClick()
            awaitDescription("日常记账金额")
            compose.onNodeWithContentDescription("数字键8", useUnmergedTree = true).performClick()
            openShortcut(scenario, LedgerShortcut.STATISTICS)
            awaitText("收支日历")
            compose.onNodeWithText("统计").assertIsSelected()
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitDescription("日常记账金额")
            compose.onNodeWithContentDescription("日常记账金额").assertTextContains("8")
        }
    }
}
