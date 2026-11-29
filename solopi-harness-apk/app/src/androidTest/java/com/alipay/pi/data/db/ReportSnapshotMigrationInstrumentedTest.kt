package com.alipay.pi.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The in-memory fixture models an old report table without the new column. */
@RunWith(AndroidJUnit4::class)
class ReportSnapshotMigrationInstrumentedTest {
    @Test fun migrationPreservesOldReportsAndLeavesSnapshotsUnavailable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE test_reports (id TEXT PRIMARY KEY NOT NULL, caseName TEXT NOT NULL)")
                    db.execSQL("INSERT INTO test_reports (id, caseName) VALUES ('old', 'existing')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_17_18.migrate(db)
            DatabaseMigrations.MIGRATION_17_18.migrate(db)
            DatabaseMigrations.MIGRATION_18_19.migrate(db)
            DatabaseMigrations.MIGRATION_18_19.migrate(db)
            DatabaseMigrations.MIGRATION_19_20.migrate(db)
            DatabaseMigrations.MIGRATION_19_20.migrate(db)
            DatabaseMigrations.MIGRATION_20_21.migrate(db)
            DatabaseMigrations.MIGRATION_20_21.migrate(db)
            db.query("SELECT id, caseName, plannedStepsJson, controlFlowTraceJson, deviceSnapshotJson, attemptTraceJson FROM test_reports").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("old", cursor.getString(0))
                assertEquals("existing", cursor.getString(1))
                assertTrue(cursor.isNull(2))
                assertTrue(cursor.isNull(3))
                assertTrue(cursor.isNull(4))
                assertTrue(cursor.isNull(5))
            }
        } finally { helper.close() }
    }
}
