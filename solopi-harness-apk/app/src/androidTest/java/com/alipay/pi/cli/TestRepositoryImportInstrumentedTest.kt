package com.alipay.pi.cli

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestCaseParameterDefinition
import com.alipay.pi.data.model.TestCaseParameterMode
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.testing.TestCaseParameterConfigs
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TestRepositoryImportInstrumentedTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: TestRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(
            context,
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = TestRepository(
            database.testCaseDao(),
            database.testReportDao(),
            database.testRunDao(),
            Gson(),
            com.alipay.pi.testing.EvidenceStorage(context.filesDir)
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun invalidMemberMakesWholeBatchWriteZeroRows() = runBlocking {
        val result = repository.importCases(
            """[{"name":"valid","steps":[]},{"name":"invalid"}]"""
        )

        assertEquals(emptyList<String>(), result)
        assertEquals(0, database.testCaseDao().count())
    }

    @Test
    fun validBatchIsInsertedTogether() = runBlocking {
        val result = repository.importCases(
            """[{"name":"one","steps":[]},{"name":"two","steps":[]}]"""
        )

        assertEquals(2, result.size)
        assertEquals(2, database.testCaseDao().count())
    }

    @Test
    fun rejectedBatchDoesNotChangeExistingCases() = runBlocking {
        repository.importCases("""{"name":"existing","steps":[]}""")

        val result = repository.importCases(
            """[{"name":"new","steps":[]},{"name":"broken","steps":[{"arguments":{}}]}]"""
        )

        assertEquals(emptyList<String>(), result)
        assertEquals(listOf("existing"), database.testCaseDao().getAll().map { it.name })
    }

    @Test
    fun metadataUpdateCanExplicitlyClearTargetPackage() = runBlocking {
        val id = repository.saveCase(
            name = "before",
            intent = "old intent",
            targetPackage = "com.example.target",
            steps = listOf(TestStep(toolName = "phone_wait"))
        )

        repository.updateCaseMetadata(id, "after", "new intent", null)

        val stored = repository.getCase(id)
        assertEquals("after", stored?.name)
        assertEquals("new intent", stored?.intent)
        assertEquals(null, stored?.targetPackage)
    }

    @Test
    fun parameterConfigRoundTripsThroughNativeExportAndImport() = runBlocking {
        val config = TestCaseParameterConfig(
            definitions = listOf(
                TestCaseParameterDefinition("account", "账号", "guest"),
                TestCaseParameterDefinition("environment", "环境", "prod")
            ),
            mode = TestCaseParameterMode.UNION,
            unionValues = listOf(
                mapOf("account" to "alice"),
                mapOf("account" to "bob", "environment" to "staging")
            )
        )
        val originalId = repository.saveCase(
            name = "parameterized",
            intent = "round trip",
            steps = listOf(TestStep(toolName = "phone_input_text", arguments = mapOf("text" to "${'$'}{account}"))),
            parameterConfig = config
        )
        val exported = repository.exportCase(originalId)!!

        val imported = repository.importCasesDetailed(exported)

        assertEquals(1, imported.caseIds.size)
        val restored = repository.getCaseParameterConfig(imported.caseIds.single())
        assertEquals(
            listOf(
                mapOf("account" to "alice", "environment" to "prod"),
                mapOf("account" to "bob", "environment" to "staging")
            ),
            TestCaseParameterConfigs.evaluate(restored).variants
        )
    }

    @Test
    fun recordedDisplaySurvivesEditingAndNativeExportImport() = runBlocking {
        val recorded = TestStep(toolName = "phone_click", arguments = mapOf("x" to 1496, "y" to 780),
            recordedDisplay = RecordedDisplay(1920, 1080, 1))
        val id = repository.saveCase(name = "recorded display", intent = "", steps = listOf(recorded))
        val edited = repository.getSteps(id).single().copy(expected = "reviewed")
        repository.updateCase(id, steps = listOf(edited))
        val imported = repository.importCasesDetailed(repository.exportCase(id)!!).caseIds.single()
        val restored = repository.getSteps(imported).single()
        assertEquals(recorded.recordedDisplay, restored.recordedDisplay)
        assertEquals("reviewed", restored.expected)
    }

    @Test
    fun incompleteOrFractionalRecordedDisplayRejectsEntireImportBatch() = runBlocking {
        for (geometry in listOf("""{"width":1920,"height":1080}""", """{"width":1920,"height":1080,"rotation":1.5}""")) {
            val result = repository.importCasesDetailed(
                """[{"name":"valid","steps":[]},{"name":"invalid","steps":[{"toolName":"phone_click","recordedDisplay":$geometry}]}]"""
            )
            assertEquals(false, result.isSuccess)
            assertEquals(0, database.testCaseDao().count())
        }
    }

    @Test
    fun invalidParameterConfigRejectsWholeNativeBatch() = runBlocking {
        val result = repository.importCasesDetailed(
            """
            [
              {"name":"valid","steps":[]},
              {
                "name":"invalid",
                "parameterConfig":{
                  "definitions":[{"name":"known"}],
                  "mode":"union",
                  "unionValues":[{"unknown":"value"}]
                },
                "steps":[]
              }
            ]
            """.trimIndent()
        )

        assertEquals(false, result.isSuccess)
        assertEquals(0, database.testCaseDao().count())
    }
}
