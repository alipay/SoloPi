package com.alipay.pi.data.db

import androidx.room.*
import com.alipay.pi.testing.TestCaseParameterConfigs
import java.util.UUID

@Entity(tableName = "test_cases")
data class TestCaseEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String,
    val intent: String,
    val targetPackage: String? = null,
    val parameterConfigJson: String = TestCaseParameterConfigs.DEFAULT_JSON,
    val stepsJson: String = "[]",          // List<TestStep> serialized via Gson
    val legacyOperationLog: String? = null,
    val legacySnapshotFingerprint: String? = null,
    val legacySourceMetadataJson: String? = null,
    val source: String = "recorded",       //TestCaseSource
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** Lightweight metadata projection for bounded list queries; step payloads stay in the database. */
data class TestCaseSummary(
    val id: String,
    val name: String,
    val intent: String,
    val targetPackage: String?,
    val source: String,
    val createdAt: Long,
    val updatedAt: Long
)

data class TestCaseReadHeader(
    val id: String, val name: String, val intent: String, val targetPackage: String?,
    val source: String, val createdAt: Long, val updatedAt: Long,
    val parameterSize: Long, val stepsSize: Long, val logSize: Long?,
    val fingerprintSize: Long?, val metadataSize: Long?
)

@Dao
interface TestCaseDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(case: TestCaseEntity)

    /** Room executes collection inserts in one transaction, so a failed batch writes zero rows. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(cases: List<TestCaseEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertNew(case: TestCaseEntity)

    @Query("SELECT COUNT(*) FROM test_cases WHERE name = :name")
    suspend fun countByName(name: String): Int

    @Query("DELETE FROM test_cases WHERE name = :name")
    suspend fun deleteByName(name: String): Int

    @Transaction
    suspend fun insertHarnessCase(case: TestCaseEntity, replace: Boolean): Int {
        val previous = countByName(case.name)
        if (previous > 0 && !replace) return -1
        if (previous > 0) deleteByName(case.name)
        insertNew(case)
        return previous
    }

    @Query("SELECT * FROM test_cases ORDER BY updatedAt DESC")
    suspend fun getAll(): List<TestCaseEntity>

    @Query("SELECT id FROM test_cases ORDER BY updatedAt DESC")
    suspend fun getAllIds(): List<String>

    @Transaction
    suspend fun getAllIndividually(): List<TestCaseEntity> = getAllIds().map { id ->
        checkNotNull(getById(id)) { "Case disappeared during transaction" }
    }

    @Query("SELECT id, name, intent, targetPackage, source, createdAt, updatedAt FROM test_cases ORDER BY updatedAt DESC, id ASC LIMIT :limit")
    suspend fun getLimited(limit: Int): List<TestCaseSummary>

    @Query("SELECT id FROM test_cases WHERE name = :name ORDER BY updatedAt DESC, id ASC LIMIT 2")
    suspend fun findIdsByName(name: String): List<String>

    @Transaction
    suspend fun findByName(name: String): List<TestCaseEntity> = findIdsByName(name).map { id ->
        checkNotNull(getById(id)) { "Case disappeared during transaction" }
    }

    @Query("SELECT * FROM test_cases ORDER BY updatedAt DESC")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<TestCaseEntity>>

    @Query("SELECT id, name, intent, targetPackage, source, createdAt, updatedAt FROM test_cases ORDER BY updatedAt DESC")
    fun observeSummaries(): kotlinx.coroutines.flow.Flow<List<TestCaseSummary>>

    @Query("""SELECT id, name, intent, targetPackage, source, createdAt, updatedAt,
        length(CAST(parameterConfigJson AS BLOB)) AS parameterSize,
        length(CAST(stepsJson AS BLOB)) AS stepsSize,
        length(CAST(legacyOperationLog AS BLOB)) AS logSize,
        length(CAST(legacySnapshotFingerprint AS BLOB)) AS fingerprintSize,
        length(CAST(legacySourceMetadataJson AS BLOB)) AS metadataSize
        FROM test_cases WHERE id = :id""")
    suspend fun getReadHeader(id: String): TestCaseReadHeader?

    @Query("SELECT substr(CAST(parameterConfigJson AS BLOB), :offset, :count) FROM test_cases WHERE id = :id")
    suspend fun parameterChunk(id: String, offset: Long, count: Int): ByteArray?
    @Query("SELECT substr(CAST(stepsJson AS BLOB), :offset, :count) FROM test_cases WHERE id = :id")
    suspend fun stepsChunk(id: String, offset: Long, count: Int): ByteArray?
    @Query("SELECT substr(CAST(legacyOperationLog AS BLOB), :offset, :count) FROM test_cases WHERE id = :id")
    suspend fun logChunk(id: String, offset: Long, count: Int): ByteArray?
    @Query("SELECT substr(CAST(legacySnapshotFingerprint AS BLOB), :offset, :count) FROM test_cases WHERE id = :id")
    suspend fun fingerprintChunk(id: String, offset: Long, count: Int): ByteArray?
    @Query("SELECT substr(CAST(legacySourceMetadataJson AS BLOB), :offset, :count) FROM test_cases WHERE id = :id")
    suspend fun metadataChunk(id: String, offset: Long, count: Int): ByteArray?

    @Transaction
    suspend fun getById(id: String): TestCaseEntity? {
        val header = getReadHeader(id) ?: return null
        suspend fun read(size: Long?, chunk: suspend (String, Long, Int) -> ByteArray?): String? {
            if (size == null) return null
            require(size <= Int.MAX_VALUE) { "Case field is too large" }
            val output = java.io.ByteArrayOutputStream()
            var offset = 0L
            while (offset < size) {
                val count = minOf(64 * 1024L, size - offset).toInt()
                val bytes = checkNotNull(chunk(id, offset + 1, count)) { "Case field unavailable" }
                check(bytes.size == count) { "Case field changed during read" }
                output.write(bytes)
                offset += count
            }
            return output.toString(Charsets.UTF_8.name())
        }
        return TestCaseEntity(header.id, header.name, header.intent, header.targetPackage,
            checkNotNull(read(header.parameterSize, ::parameterChunk)), checkNotNull(read(header.stepsSize, ::stepsChunk)),
            read(header.logSize, ::logChunk), read(header.fingerprintSize, ::fingerprintChunk),
            read(header.metadataSize, ::metadataChunk), header.source, header.createdAt, header.updatedAt)
    }

    @Query("DELETE FROM test_cases WHERE id = :id")
    suspend fun delete(id: String)

    @Query("""DELETE FROM test_cases WHERE id = :id AND name = :name AND intent = :intent
        AND targetPackage IS :targetPackage AND parameterConfigJson = :parameterConfigJson
        AND stepsJson = :stepsJson AND legacyOperationLog IS :legacyOperationLog
        AND legacySnapshotFingerprint IS :legacySnapshotFingerprint
        AND legacySourceMetadataJson IS :legacySourceMetadataJson
        AND source = :source AND createdAt = :createdAt AND updatedAt = :updatedAt
        AND (:requireUniqueName = 0 OR (SELECT COUNT(*) FROM test_cases WHERE name = :name) = 1)""")
    suspend fun deleteIfUnchanged(
        id: String, name: String, intent: String, targetPackage: String?, parameterConfigJson: String,
        stepsJson: String, legacyOperationLog: String?, legacySnapshotFingerprint: String?, legacySourceMetadataJson: String?, source: String,
        createdAt: Long, updatedAt: Long, requireUniqueName: Boolean
    ): Int

    @Query("SELECT COUNT(*) FROM test_cases")
    suspend fun count(): Int
}
