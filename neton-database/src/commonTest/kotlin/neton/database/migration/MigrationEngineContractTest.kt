package neton.database.migration

import neton.core.module.MigrationDialect
import neton.core.module.MigrationScript
import neton.core.module.MigrationSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DB-MIG-2 — Engine state-matrix contract frozen (DB-MIG embed refactor: scripts 直接走
 * MigrationSource,无文件 IO)。
 *
 * 覆盖:
 *   - STATUS 5 个状态 (PENDING / EXECUTED / CHECKSUM_MISMATCH / FAILED / MISSING_ON_DISK)
 *   - FAILED 优先级吃掉同行的 CHECKSUM_MISMATCH
 *   - UP 三道防御 (failed-row / checksum-mismatch / pending-empty)
 *   - VERIFY 三种结果 (无表 / 全 ok / mismatch+missing)
 *   - 所有命令路径都按 (module_id, version) 复合键 lookup
 *
 * 用 [FakeMigrationDb] 注入 history 状态;脚本走 embed 形态: MigrationSource(moduleId,
 * dialect, scripts=[MigrationScript(version, desc, content, checksum)])。
 */
class MigrationEngineContractTest {
    @Test
    fun legacyMigrationSignaturesPreserveLockAndFailureMetadata() {
        val config: (MigrationDialect, String) -> MigrationConfig = ::MigrationConfig
        val original = config(MigrationDialect.POSTGRESQL, "history")
        assertEquals(60, original.lockTimeoutSeconds)
        val configured = original.copy(lockTimeoutSeconds = 3)
        val copyConfig: (MigrationDialect, String) -> MigrationConfig = configured::copy
        assertEquals(3, copyConfig(MigrationDialect.POSTGRESQL, "other").lockTimeoutSeconds)
        assertEquals(configured, configured.copy())

        val abort: (String, List<String>) -> MigrationResult.Aborted = MigrationResult::Aborted
        val failed = abort("failed", emptyList())
        assertEquals(MigrationError.MIGRATION_FAILED, failed.code)
        assertNull(failed.status)
        val status = MigrationResult.Status("history", true, emptyList(), emptyList())
        val typed = failed.copy(code = MigrationError.MIGRATION_LOCK_LOST, status = status)
        val copyFailure: (String, List<String>) -> MigrationResult.Aborted = typed::copy
        val copied = copyFailure("lost", listOf("warning"))
        assertEquals(MigrationError.MIGRATION_LOCK_LOST, copied.code)
        assertEquals(status, copied.status)
        assertEquals(typed, typed.copy())
    }


    private val config = MigrationConfig(
        dialect = MigrationDialect.POSTGRESQL,
        historyTable = "test_migrations",
    )

    /** 单脚本构造帮手。 */
    private fun script(version: String, checksum: String, module: String = "test"): MigrationScript =
        MigrationScript(
            version = version,
            description = "test_$version",
            content = "-- fake content for $module V$version $checksum",
            checksum = checksum,
        )

    /** 把多个 (module, version, checksum) 打包成按 module 分组的 source 列表(保持声明顺序)。 */
    private fun sourcesOf(vararg entries: Triple<String, String, String>): List<MigrationSource> {
        // 按 module 分组,保持首次出现顺序
        val byModule = linkedMapOf<String, MutableList<MigrationScript>>()
        for ((module, version, checksum) in entries) {
            byModule.getOrPut(module) { mutableListOf() } += script(version, checksum, module)
        }
        return byModule.map { (moduleId, scripts) ->
            MigrationSource(moduleId, MigrationDialect.POSTGRESQL, scripts)
        }
    }

    private fun history(
        module: String,
        version: String,
        checksum: String,
        success: Boolean = true,
        error: String? = null,
    ): SchemaHistoryRepository.Row = SchemaHistoryRepository.Row(
        moduleId = module,
        version = version,
        description = "test_$version",
        checksum = checksum,
        installedAt = 1700000000_000L,
        executionMs = 5L,
        success = success,
        errorMessage = error,
    )

    // ============================================================
    // STATUS state matrix (audit 点 #4 + #3)
    // ============================================================

    @Test
    fun status_noHistoryTable_allScriptsArePending() = runTest {
        val db = FakeMigrationDb(initialRows = null)
        val engine = MigrationEngine(db, config)
        val sources = sourcesOf(
            Triple("game", "001", "ck1"),
            Triple("game", "002", "ck2"),
        )

        val r = engine.run(MigrationCommand.STATUS, sources) as MigrationResult.Status
        assertEquals(false, r.historyExists)
        assertEquals(2, r.pendingCount)
        assertEquals(0, r.executedCount)
        assertEquals(0, r.mismatchCount)
        assertEquals(0, r.failedCount)
        assertTrue(r.scripts.all { it.state == MigrationResult.ScriptState.PENDING })
    }

    @Test
    fun status_executed_matchingChecksum() = runTest {
        val db = FakeMigrationDb(initialRows = listOf(history("game", "001", "ck1")))
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sourcesOf(Triple("game", "001", "ck1")),
        ) as MigrationResult.Status
        assertEquals(1, r.executedCount)
        assertEquals(0, r.pendingCount)
    }

    @Test
    fun status_checksumMismatch_detected() = runTest {
        val db = FakeMigrationDb(initialRows = listOf(history("game", "001", "history_ck")))
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sourcesOf(Triple("game", "001", "disk_ck")),
        ) as MigrationResult.Status
        assertEquals(1, r.mismatchCount)
        val view = r.scripts.first()
        assertEquals(MigrationResult.ScriptState.CHECKSUM_MISMATCH, view.state)
        assertEquals("disk_ck", view.diskChecksum)
        assertEquals("history_ck", view.historyChecksum)
    }

    @Test
    fun status_missingOnDisk_detected() = runTest {
        val db = FakeMigrationDb(initialRows = listOf(history("game", "001", "ck1")))
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sources = emptyList(), // 磁盘空 (无 source 声明)
        ) as MigrationResult.Status
        assertEquals(0, r.pendingCount)
        assertEquals(0, r.executedCount)
        val view = r.scripts.first()
        assertEquals(MigrationResult.ScriptState.MISSING_ON_DISK, view.state)
        assertNull(view.diskChecksum)
    }

    @Test
    fun status_failed_isReported() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(history("game", "001", "ck1", success = false, error = "boom"))
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sourcesOf(Triple("game", "001", "ck1")),
        ) as MigrationResult.Status
        assertEquals(1, r.failedCount)
        val view = r.scripts.first()
        assertEquals(MigrationResult.ScriptState.FAILED, view.state)
        assertEquals("boom", view.errorMessage)
    }

    /**
     * Audit 点 #4 (优先级 contract): FAILED 优先于 CHECKSUM_MISMATCH。
     */
    @Test
    fun status_failedPriority_overridesChecksumMismatch() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(history("game", "001", "old_ck", success = false, error = "boom"))
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sourcesOf(Triple("game", "001", "new_ck")),
        ) as MigrationResult.Status
        assertEquals(1, r.failedCount)
        assertEquals(0, r.mismatchCount, "FAILED must take priority over CHECKSUM_MISMATCH")
        assertEquals(MigrationResult.ScriptState.FAILED, r.scripts.first().state)
    }

    /**
     * Audit 点 #5: (module_id, version) 复合键。
     * 不同 module 的同 version 不冲突。
     */
    @Test
    fun status_crossModule_sameVersion_doesNotCollide() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(
                history("payment", "001", "pay_ck"),
                history("member", "001", "mem_ck"),
            )
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.STATUS,
            sourcesOf(
                Triple("payment", "001", "pay_ck"),
                Triple("member", "001", "mem_ck"),
                Triple("game", "001", "game_ck"),
            ),
        ) as MigrationResult.Status
        assertEquals(2, r.executedCount)
        assertEquals(1, r.pendingCount)
        assertEquals(0, r.mismatchCount)
    }

    // ============================================================
    // UP 防御 (audit 点 #2)
    // ============================================================

    @Test
    fun up_failedRow_aborts_noManualRetry() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(history("game", "001", "ck", success = false, error = "boom"))
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            sourcesOf(Triple("game", "001", "ck"), Triple("game", "002", "ck2")),
        )
        assertTrue(r is MigrationResult.Aborted, "got: $r")
        assertTrue(r.reason.contains("manual intervention"), "abort msg: ${r.reason}")
        assertTrue(r.reason.contains("[game]V001"), "abort msg should name failed row")
    }

    @Test
    fun up_checksumMismatch_aborts_beforePending() = runTest {
        val db = FakeMigrationDb(initialRows = listOf(history("game", "001", "history_ck")))
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            sourcesOf(
                Triple("game", "001", "disk_ck"),
                Triple("game", "002", "newest"),
            ),
        )
        assertTrue(r is MigrationResult.Aborted, "got: $r")
        assertTrue(r.reason.contains("checksum mismatch"))
        assertTrue(db.executedSql.none { it.contains("V002") })
    }

    @Test
    fun up_noPending_returnsUpWithSkipped() = runTest {
        val db = FakeMigrationDb(initialRows = listOf(history("game", "001", "ck1")))
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            sourcesOf(Triple("game", "001", "ck1")),
        ) as MigrationResult.Up
        assertTrue(r.ok)
        assertEquals(0, r.applied.size)
        assertEquals(1, r.skipped)
        assertNull(r.failedAt)
    }

    @Test
    fun up_appliesPending_writesHistory_inOrder() = runTest {
        val db = FakeMigrationDb(initialRows = emptyList())
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            sourcesOf(
                Triple("game", "001", "ck1"),
                Triple("game", "002", "ck2"),
            ),
        ) as MigrationResult.Up
        assertTrue(r.ok)
        assertEquals(2, r.applied.size)
        assertEquals("001", r.applied[0].version)
        assertEquals("002", r.applied[1].version)
        val ddl = db.executedSql.firstOrNull { it.contains("CREATE TABLE IF NOT EXISTS") }
        assertNotNull(ddl)
        val inserts = db.executedSql.filter { it.startsWith("INSERT INTO \"public\".\"test_migrations\"") }
        assertEquals(2, inserts.size)
        assertTrue(
            db.historyInsertTransactionDepths.all { it > 0 },
            "PostgreSQL success history must be written in the script transaction",
        )
    }

    @Test
    fun up_scriptCanChangePostgresSearchPath_historyStillUsesQualifiedTable() = runTest {
        val db = FakeMigrationDb(initialRows = emptyList())
        val engine = MigrationEngine(db, config)

        val result = engine.run(
            MigrationCommand.UP,
            listOf(
                MigrationSource(
                    moduleId = "payment",
                    dialect = MigrationDialect.POSTGRESQL,
                    scripts = listOf(
                        MigrationScript(
                            version = "001",
                            description = "pg_dump_style",
                            content = """
                                SELECT pg_catalog.set_config('search_path', '', false);
                                CREATE TABLE public.pay_apps (id BIGINT NOT NULL);
                            """.trimIndent(),
                            checksum = "ck-payment-001",
                        ),
                    ),
                ),
            ),
        ) as MigrationResult.Up

        assertTrue(result.ok)
        assertTrue(
            db.executedSql.any { it.startsWith("INSERT INTO \"public\".\"test_migrations\"") },
            "history writes must be schema-qualified because migration scripts may change search_path",
        )
    }

    @Test
    fun up_postgres_resetsSearchPathToDefault_aroundEachScript() = runTest {
        val db = FakeMigrationDb(initialRows = emptyList())
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            listOf(
                MigrationSource(
                    moduleId = "gw",
                    dialect = MigrationDialect.POSTGRESQL,
                    scripts = listOf(
                        MigrationScript(
                            version = "001",
                            description = "probe",
                            content = "CREATE TABLE gw_probe (id BIGINT NOT NULL);",
                            checksum = "ck-gw-001",
                        ),
                    ),
                ),
            ),
        ) as MigrationResult.Up
        assertTrue(r.ok)
        // PG 迁移事务双向复位 search_path 到连接默认值：脚本前隔离上一脚本/连接的污染(如 pg_dump 风格的
        // set_config('search_path','',false))；脚本后复位保证本脚本若自身污染(尤其最后一个 migration)也在提交前
        // 清理、连接干净归还池。用会话级 SET(非 LOCAL)、TO DEFAULT(不硬编码 public，尊重自定义 schema)。
        val resets = db.executedSql.withIndex()
            .filter { it.value.trim() == "SET search_path TO DEFAULT" }.map { it.index }
        val ddl = db.executedSql.indexOfFirst { it.contains("CREATE TABLE gw_probe") }
        assertEquals(2, resets.size, "脚本前后各一次复位；resets=$resets sql=${db.executedSql}")
        assertTrue(ddl >= 0, "脚本 DDL 应已执行；sql=${db.executedSql}")
        assertTrue(
            resets.first() < ddl && ddl < resets.last(),
            "顺序须为 reset → DDL → reset: resets=$resets ddl=$ddl sql=${db.executedSql}",
        )
    }

    @Test
    fun up_coldStart_commitsHistoryCreationBeforeUsingAnotherSession() = runTest {
        val db = FakeMigrationDb(
            initialRows = null,
            historyCreateRequiresCommit = true,
        )
        val engine = MigrationEngine(db, config)

        val result = engine.run(
            MigrationCommand.UP,
            sourcesOf(Triple("game", "001", "ck1")),
        ) as MigrationResult.Up

        assertTrue(result.ok)
        assertEquals(1, result.applied.size)
        assertTrue(db.executedSql.any { it.startsWith("CREATE TABLE IF NOT EXISTS") })
    }

    @Test
    fun up_scriptFailure_writesFailedHistory_andReturnsFailedAt() = runTest {
        val db = FakeMigrationDb(
            initialRows = emptyList(),
            onScriptStatement = { stmt ->
                // 让 V002 的第二条业务语句失败
                if (stmt.contains("fail-me")) RuntimeException("intentional") else null
            },
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.UP,
            listOf(
                MigrationSource(
                    moduleId = "game",
                    dialect = MigrationDialect.POSTGRESQL,
                    scripts = listOf(
                        script("001", "ck1"),
                        MigrationScript(
                            version = "002",
                            description = "boom",
                            content = "CREATE TABLE ok (id INT); SELECT 'fail-me';",
                            checksum = "ck2",
                        ),
                    ),
                ),
            ),
        ) as MigrationResult.Up
        assertEquals(false, r.ok)
        assertEquals(1, r.applied.size, "V001 should have applied before V002 failed")
        val failed = r.failedAt
        assertNotNull(failed)
        assertEquals("002", failed.version)
        assertEquals(false, failed.success)
        assertTrue(failed.errorMessage?.contains("intentional") == true)
    }

    // ============================================================
    // VERIFY 路径 (audit 点 #3)
    // ============================================================

    @Test
    fun verify_noHistoryTable_aborts() = runTest {
        val db = FakeMigrationDb(initialRows = null)
        val engine = MigrationEngine(db, config)
        val r = engine.run(MigrationCommand.VERIFY, emptyList())
        assertTrue(r is MigrationResult.Aborted)
        assertTrue(r.reason.contains("does not exist"))
    }

    @Test
    fun verify_allMatch_returnsOk() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(history("game", "001", "ck1"), history("game", "002", "ck2"))
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.VERIFY,
            sourcesOf(Triple("game", "001", "ck1"), Triple("game", "002", "ck2")),
        ) as MigrationResult.Verify
        assertTrue(r.ok)
        assertEquals(2, r.verifiedCount)
        assertTrue(r.mismatches.isEmpty())
        assertTrue(r.missing.isEmpty())
    }

    @Test
    fun verify_mismatchAndMissing_reportedSeparately() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(
                history("game", "001", "history_ck"),
                history("game", "002", "ck2"),
                history("payment", "001", "pay_ck"), // disk missing
            )
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.VERIFY,
            sourcesOf(
                Triple("game", "001", "disk_ck"), // mismatch
                Triple("game", "002", "ck2"),
            ),
        ) as MigrationResult.Verify
        assertEquals(false, r.ok)
        assertEquals(3, r.verifiedCount)
        assertEquals(1, r.mismatches.size)
        assertEquals("game", r.mismatches.first().moduleId)
        assertEquals(1, r.missing.size)
        assertEquals("payment", r.missing.first().moduleId)
    }

    @Test
    fun verify_failedHistoryRows_areExcludedFromCheck() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(
                history("game", "001", "ck1", success = true),
                history("game", "002", "ck2", success = false, error = "boom"),
            )
        )
        val engine = MigrationEngine(db, config)
        val r = engine.run(
            MigrationCommand.VERIFY,
            sourcesOf(Triple("game", "001", "ck1")),
        ) as MigrationResult.Verify
        assertTrue(r.ok, "verify ignores failed rows; mismatches=${r.mismatches} missing=${r.missing}")
        assertEquals(1, r.verifiedCount)
    }

    // ============================================================
    // 命令路径全部使用 (module_id, version) 复合键 — explicit smoke
    // ============================================================

    @Test
    fun allCommands_useCompositeKey() = runTest {
        val db = FakeMigrationDb(
            initialRows = listOf(history("a", "001", "ck"), history("b", "001", "ck"))
        )
        val sources = sourcesOf(Triple("a", "001", "ck"), Triple("b", "001", "ck"))

        val engine = MigrationEngine(db, config)
        val s = engine.run(MigrationCommand.STATUS, sources) as MigrationResult.Status
        assertEquals(2, s.executedCount)

        val v = engine.run(MigrationCommand.VERIFY, sources) as MigrationResult.Verify
        assertTrue(v.ok)

        val u = engine.run(MigrationCommand.UP, sources) as MigrationResult.Up
        assertTrue(u.ok)
        assertEquals(0, u.applied.size)
    }

    @Test
    fun planIsReadOnlyAndOrderedLikeUp() = runTest {
        val db = FakeMigrationDb()
        val engine = MigrationEngine(db, config)
        val sources = sourcesOf(Triple("z", "10", "a"), Triple("z", "2", "b"), Triple("a", "1", "c"))
        val plan = engine.plan(sources)
        assertTrue(db.executedSql.isEmpty())
        assertNull(plan.blocker)
        assertEquals(listOf("b", "a", "c"), plan.pending.map { it.diskChecksum })
        val up = engine.run(MigrationCommand.UP, sources) as MigrationResult.Up
        assertEquals(plan.pending.map { it.moduleId to it.version }, up.applied.map { it.moduleId to it.version })
        assertTrue(engine.plan(sources).pending.isEmpty())
    }

    @Test
    fun planAndUpAgreeOnMissingHistoryScript() = runTest {
        val engine = MigrationEngine(FakeMigrationDb(listOf(history("old", "001", "ck"))), config)
        assertEquals(MigrationError.SCRIPT_MISSING, engine.plan(emptyList()).blocker?.code)
        val aborted = engine.run(MigrationCommand.UP, emptyList()) as MigrationResult.Aborted
        assertEquals(MigrationError.SCRIPT_MISSING, aborted.code)
    }
}
