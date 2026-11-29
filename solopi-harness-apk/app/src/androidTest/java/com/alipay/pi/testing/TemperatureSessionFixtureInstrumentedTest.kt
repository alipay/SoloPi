package com.alipay.pi.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.DatabaseMigrations
import com.alipay.pi.data.db.PerformanceSessionStatus
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Cleanup only the stopped, uniquely named session created by the isolated driver. */
@RunWith(AndroidJUnit4::class)
class TemperatureSessionFixtureInstrumentedTest {
    @Test fun cleanup(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTemperature") == "1")
        val id = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(id).toString() == id)
        val sessionId = "temperature-fixture-$id"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "pi_db")
            .addMigrations(DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).build()
        try {
            val session = db.performanceSessionDao().getById(sessionId)
            if (session != null) {
                check(session.name == sessionId && session.targetPackage == "com.alipay.pi.test")
                check(session.status != PerformanceSessionStatus.RUNNING)
                db.performanceSessionDao().delete(sessionId)
            }
        } finally { db.close() }
    }
}
