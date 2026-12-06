package com.zhuangxiu.ledger

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.zhuangxiu.ledger.data.repository.BackupDatabaseValidator
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupDatabaseValidatorTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rejectsFileWithOnlySqliteHeader() {
        val file = temp.newFile("corrupt.db")
        file.writeBytes("SQLite format 3\u0000".toByteArray() + ByteArray(256))
        assertThrows(IOException::class.java) { BackupDatabaseValidator.validate(file, 1, "expected") }
    }

    @Test fun acceptsMatchingDatabaseButRejectsDifferentSchemaOrVersion() {
        val file = temp.newFile("backup.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.version = 1
            it.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            it.execSQL("INSERT INTO room_master_table VALUES (42, 'expected')")
        }
        BackupDatabaseValidator.validate(file, 1, "expected")
        assertThrows(IOException::class.java) { BackupDatabaseValidator.validate(file, 1, "other") }
        assertThrows(IOException::class.java) { BackupDatabaseValidator.validate(file, 2, "expected") }
    }

    @Test fun rejectsDatabasesWithTriggersOrViews() {
        val triggerDb = temp.newFile("trigger.db")
        SQLiteDatabase.openOrCreateDatabase(triggerDb, null).use {
            it.version = 1
            it.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            it.execSQL("INSERT INTO room_master_table VALUES (42, 'expected')")
            it.execSQL("CREATE TABLE items (id INTEGER PRIMARY KEY)")
            it.execSQL("CREATE TRIGGER evil_trigger AFTER INSERT ON items BEGIN SELECT 1; END")
        }
        assertThrows(IOException::class.java) { BackupDatabaseValidator.validate(triggerDb, 1, "expected") }

        val viewDb = temp.newFile("view.db")
        SQLiteDatabase.openOrCreateDatabase(viewDb, null).use {
            it.version = 1
            it.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            it.execSQL("INSERT INTO room_master_table VALUES (42, 'expected')")
            it.execSQL("CREATE VIEW evil_view AS SELECT 1")
        }
        assertThrows(IOException::class.java) { BackupDatabaseValidator.validate(viewDb, 1, "expected") }
    }
}
