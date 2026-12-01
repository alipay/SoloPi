package com.alipay.pi.skill.builtin

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.ReplayPermissionRequirement
import com.alipay.pi.skill.requiring
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.DirectRecordingState
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.ReplayParameterSets
import com.alipay.pi.testing.ReplayCaseFingerprint
import com.alipay.pi.testing.ReplayOptions
import com.alipay.pi.testing.TestExecutionEngine
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * Built-in test workflow shared by the protected host CLI, app UI, and optional Agent loop.
 * The authoritative Harness path discovers and calls these tools from the desktop CLI; no in-app
 * natural-language or model configuration is required.
 *
 * Replay itself goes through [TestExecutionEngine.replay] (the same path the UI and the
 * TestReplayService use), so retry/wait/continueOnFailure semantics are honored and a
 * [com.alipay.pi.data.db.TestReportEntity] is always persisted.
 */
class TestRunSkill(
    private val testRepository: TestRepository,
    private val executionEngine: TestExecutionEngine,
    private val directRecordingCoordinator: DirectRecordingCoordinator,
    private val gson: Gson,
    private val accessibilityReady: () -> Boolean = { AccessibilityCoreService.isRunning() },
    private val accessibilityGranted: () -> Boolean = accessibilityReady,
) : Skill {
    override val id = "builtin_test_run"
    override val displayName = "测试用例运行"
    override val description = "管理测试用例完整生命周期：支持 Host CLI 获取、直接录制、保存、单例回放、批量/多次/参数化执行并返回结构化结果。"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions() = listOf(
        ToolDefinition(
            name = "list_test_cases",
            description = "列出所有已保存的测试用例及其步骤数与最近一次报告状态。返回 [{id,name,intent,steps,lastStatus}]。",
            parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("keyword", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "可选：按名称/意图模糊过滤")
                    })
                })
            }
        ),
        ToolDefinition(
            name = "get_test_case",
            description = "按完整 id、唯一 id 前缀、名称或意图获取完整测试用例。匹配多个用例时返回歧义错误。",
            parameters = objectSchema(
                properties = JsonObject().apply {
                    add("case", stringParameter("用例完整 id、唯一 id 前缀，或名称/意图子串"))
                },
                required = "case"
            )
        ),
        ToolDefinition(
            name = "start_test_case_recording",
            description = "开始记录目标应用操作。rawTouchMode 是显式单指轨迹模式，需本机 ADB；自绘敏感输入无法识别，禁止在此模式输入秘密。默认使用无障碍事件并保护已有草稿。",
            parameters = objectSchema(
                properties = JsonObject().apply {
                    add("targetPackage", stringParameter("可选：目标应用包名"))
                    add("name", stringParameter("可选：保存时使用的建议用例名"))
                    add("intent", stringParameter("可选：保存时使用的建议测试意图"))
                    add("rawTouchMode", booleanParameter("显式启用单指轨迹录制；需目标包名和本机 ADB，不得用于输入秘密"))
                    add("replace", JsonObject().apply {
                        addProperty("type", "boolean")
                        addProperty("description", "显式丢弃已有活动录制或未保存草稿后重新开始；默认 false")
                    })
                }
            )
        ),
        ToolDefinition(
            name = "get_test_case_recording_status",
            description = "获取当前用例录制状态、目标应用、建议元数据、完整草稿步骤和 500 步上限状态。",
            parameters = objectSchema(JsonObject())
        ),
        ToolDefinition(
            name = "stop_test_case_recording",
            description = "停止活动录制并将非空草稿保存为测试用例，返回 caseId 和完整用例；保存失败时保留草稿。",
            parameters = objectSchema(
                properties = JsonObject().apply {
                    add("name", stringParameter("可选：覆盖开始录制时的建议用例名"))
                    add("intent", stringParameter("可选：覆盖开始录制时的建议测试意图"))
                }
            )
        ),
        ToolDefinition(
            name = "discard_test_case_recording",
            description = "显式丢弃当前活动录制或未保存草稿，并返回清空后的录制状态。",
            parameters = objectSchema(JsonObject())
        ),
        ToolDefinition(
            name = "cancel_test_run",
            description = "取消当前设备上的测试回放；已执行步骤会保存为中止报告。",
            parameters = objectSchema(JsonObject())
        ),
        ToolDefinition(
            name = "run_test_case",
            description = "按名称或 id 前缀回放一个测试用例，等待完成并返回报告摘要 {status,passed,total,durationMs,errorMsg,reportId}。含截图断言的用例会做 LLM 视觉判定。",
            parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("case", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "用例 id 前缀，或名称/意图子串")
                    })
                    add("restartApp", booleanParameter("可选：按次覆盖是否重启目标；显式 true 时重启失败即中止"))
                    add("caseFingerprint", stringParameter("可选：get_test_case 返回的用例 SHA-256 指纹"))
                    add("targetPackage", stringParameter("可选：本次替代目标包名，要求开启允许回放不同应用"))
                })
                add("required", JsonArray().apply { add("case") })
            }
        ),
        ToolDefinition(
            name = "run_all_test_cases",
            description = "批量回放所有已保存的测试用例（测试套件），返回每个用例的报告摘要列表。单用例失败不影响后续。",
            parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("keyword", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "可选：只跑名称/意图匹配子串的用例")
                    })
                })
            }
        ),
        ToolDefinition(
            name = "run_test_plan",
            description = "按给定用例 ids 执行测试计划：支持每用例迭代次数、参数变体和可选运行名。未显式传参时消费各用例保存的默认/独立/联合参数配置；所有执行聚合成一份 TestRun。",
            parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("caseIds", JsonObject().apply {
                        addProperty("type", "array")
                        add("items", JsonObject().apply { addProperty("type", "string") })
                        addProperty("description", "要运行的用例 id 列表（多选用例合并报告）")
                    })
                    add("iterationsPerCase", JsonObject().apply {
                        addProperty("type", "integer")
                        addProperty("description", "每个用例执行的次数，>1 即为压测。默认 1")
                    })
                    add("runName", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "可选：本次运行的名称，便于在报告列表识别")
                    })
                    add("restartApp", booleanParameter("可选：按次覆盖是否重启目标；显式 true 时重启失败即中止"))
                    add("caseFingerprints", JsonObject().apply {
                        addProperty("type", "object")
                        addProperty("description", "可选：用例 ID 到 get_test_case 返回的 SHA-256 指纹的映射")
                        add("additionalProperties", JsonObject().apply { addProperty("type", "string") })
                    })
                    add("parameterSets", JsonObject().apply {
                        addProperty("type", "array")
                        addProperty("description", "可选：参数对象数组；用例步骤中的 ${'$'}{变量名} 会按每组参数替换")
                        add("items", JsonObject().apply {
                            addProperty("type", "object")
                            addProperty("description", "键为变量名，值只能是字符串、数字或布尔值")
                        })
                    })
                    add("resolvedCaseParameterSets", JsonObject().apply {
                        addProperty("type", "object")
                        addProperty("description", "可选：按用例 id 保存的精确参数快照；仅供确定性重跑")
                        add("additionalProperties", JsonObject().apply {
                            addProperty("type", "array")
                            add("items", JsonObject().apply { addProperty("type", "object") })
                        })
                    })
                    add("reuseParametersFromRunId", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "可选：精确复用历史 Run 已解析的逐用例参数快照，用于确定性重跑")
                    })
                })
                add("required", JsonArray().apply { add("caseIds") })
            }
        )
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = when (toolCall.name) {
        "list_test_cases" -> listCases(toolCall)
        "get_test_case" -> getCase(toolCall)
        "start_test_case_recording" -> startRecording(toolCall)
        "get_test_case_recording_status" -> recordingStatus(toolCall)
        "stop_test_case_recording" -> stopRecording(toolCall)
        "discard_test_case_recording" -> discardRecording(toolCall)
        "cancel_test_run" -> if (executionEngine.cancelReplay()) {
            ToolResult(toolCall.id, JsonObject().apply { addProperty("cancelRequested", true) }.toString())
        } else {
            failure(toolCall, "NO_ACTIVE_TEST_RUN", "No test run is active")
        }
        "run_test_case" -> reportReplayPermission { runCase(toolCall) }
        "run_all_test_cases" -> reportReplayPermission { runAllCases(toolCall) }
        "run_test_plan" -> reportReplayPermission { runTestPlan(toolCall) }
        else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
    }

    private suspend fun reportReplayPermission(run: suspend () -> ToolResult): ToolResult {
        val requirement = ReplayPermissionRequirement()
        val result = withContext(requirement) { run() }
        return requirement.permission?.let(result::requiring) ?: result
    }

    private suspend fun getCase(toolCall: ToolCall): ToolResult {
        val key = stringArg(toolCall, "case")
            ?: return failure(toolCall, "CASE_SELECTOR_REQUIRED", "case is required")
        return when (val selection = selectTestCase(testRepository.getAllCases(), key)) {
            is TestCaseSelection.Found -> ToolResult(toolCall.id, caseJson(selection.case).toString())
            TestCaseSelection.Missing -> failure(
                toolCall,
                "TEST_CASE_NOT_FOUND",
                "no test case matching '$key'"
            )
            is TestCaseSelection.Ambiguous -> failure(
                toolCall,
                "AMBIGUOUS_TEST_CASE",
                "multiple test cases match '$key'",
                JsonObject().apply {
                    add("matches", JsonArray().apply {
                        selection.cases.forEach { candidate ->
                            add(JsonObject().apply {
                                addProperty("id", candidate.id)
                                addProperty("name", candidate.name)
                                addProperty("intent", candidate.intent)
                            })
                        }
                    })
                }
            )
        }
    }

    private suspend fun startRecording(toolCall: ToolCall): ToolResult {
        val replace = booleanArg(toolCall, "replace") ?: false
        val targetPackage = stringArg(toolCall, "targetPackage")
        val rawTouchMode = booleanArg(toolCall, "rawTouchMode") ?: false
        if (rawTouchMode && targetPackage == null) return failure(toolCall, "INVALID_TARGET_PACKAGE", "Raw touch mode requires a target package")
        val name = stringArg(toolCall, "name")
        val intent = stringArg(toolCall, "intent")
        if (targetPackage != null && !PACKAGE_NAME.matches(targetPackage)) {
            return failure(toolCall, "INVALID_TARGET_PACKAGE", "targetPackage is not a valid Android package name")
        }
        if (name != null && name.length > MAX_CASE_NAME_LENGTH) {
            return failure(toolCall, "INVALID_CASE_NAME", "name cannot exceed $MAX_CASE_NAME_LENGTH characters")
        }
        if (intent != null && intent.length > MAX_CASE_INTENT_LENGTH) {
            return failure(toolCall, "INVALID_CASE_INTENT", "intent cannot exceed $MAX_CASE_INTENT_LENGTH characters")
        }
        val current = directRecordingCoordinator.state.value
        if ((current.isRecording || current.hasDraft) && !replace) {
            return failure(
                toolCall,
                if (current.isRecording) "RECORDING_ALREADY_ACTIVE" else "RECORDING_DRAFT_EXISTS",
                if (current.isRecording) "A test-case recording is already active" else "An unsaved recording draft already exists"
            )
        }
        if (!accessibilityReady()) {
            val result = failure(toolCall, "ACCESSIBILITY_NOT_CONNECTED", "Accessibility service is not connected")
            return if (accessibilityGranted()) result else result.requiring(CapabilityPermission.ACCESSIBILITY)
        }
        if (replace && !directRecordingCoordinator.discardAndAwait(current)) {
            return failure(toolCall, "RECORDING_CHANGED", "Recording changed before it could be replaced")
        }
        if (targetPackage == null) {
            if (!directRecordingCoordinator.start(null, name, intent)) {
                return failure(toolCall, "TEST_EXECUTION_ACTIVE", "A test execution is active")
            }
        } else {
            when (directRecordingCoordinator.startTarget(targetPackage, name, intent, rawTouchMode)) {
                RecordingStartResult.STARTED -> Unit
                RecordingStartResult.BUSY -> return failure(toolCall, "TEST_EXECUTION_ACTIVE", "A test execution is active")
                RecordingStartResult.TARGET_UNAVAILABLE -> return failure(toolCall, "TARGET_UNAVAILABLE", "Target app is not installed or launchable")
                RecordingStartResult.LAUNCH_FAILED -> return failure(toolCall, "TARGET_LAUNCH_FAILED", "Unable to launch target app")
                RecordingStartResult.LAUNCH_UNCONFIRMED -> return failure(toolCall, "TARGET_LAUNCH_UNCONFIRMED", "Target window was not observed; Android may have blocked the launch")
                RecordingStartResult.LOCAL_ADB_REQUIRED -> return failure(toolCall, "RAW_TOUCH_UNAVAILABLE", "Local ADB is required for touch recording")
                    .requiring(CapabilityPermission.LOCAL_ADB)
                RecordingStartResult.RAW_UNAVAILABLE -> return failure(toolCall, "RAW_TOUCH_UNAVAILABLE", "Local touch recording is unavailable")
                RecordingStartResult.MULTI_TOUCH_UNAVAILABLE -> return failure(toolCall, "MULTI_TOUCH_UNAVAILABLE", "Two-finger recording is not supported for this touchscreen protocol")
                RecordingStartResult.FLOATING_RAW_CONFLICT -> return failure(toolCall, "FLOATING_RAW_CONFLICT", "Raw touch recording requires floating controls to be disabled")
            }
        }
        return ToolResult(toolCall.id, recordingStateJson(directRecordingCoordinator.state.value).toString())
    }

    private fun recordingStatus(toolCall: ToolCall): ToolResult = ToolResult(
        toolCall.id,
        recordingStateJson(directRecordingCoordinator.state.value).toString()
    )

    private suspend fun stopRecording(toolCall: ToolCall): ToolResult {
        val current = directRecordingCoordinator.state.value
        if (!current.isRecording) {
            return failure(toolCall, "RECORDING_NOT_ACTIVE", "No active test-case recording")
        }
        directRecordingCoordinator.stopAndAwait(current.recordingId)
        val draft = directRecordingCoordinator.state.value
        if (draft.recordingId != current.recordingId || draft.isRecording) {
            return failure(toolCall, "RECORDING_CHANGED", "The recording changed before it could be saved")
        }
        if (draft.inputTooLong) return failure(toolCall, "RECORDING_INPUT_TOO_LONG",
            "Input exceeded the recording limit; review the draft before saving", JsonObject().apply {
                add("recording", recordingStateJson(draft))
            })
        if (draft.steps.isEmpty()) {
            return failure(toolCall, "RECORDING_DRAFT_EMPTY", "The recording contains no reusable steps", JsonObject().apply {
                add("recording", recordingStateJson(draft))
            })
        }
        val name = stringArg(toolCall, "name") ?: draft.suggestedName
            ?: "SoloPi-AI recording ${System.currentTimeMillis()}"
        val intent = stringArg(toolCall, "intent") ?: draft.suggestedIntent.orEmpty()
        return try {
            val caseId = testRepository.saveCase(
                name = name,
                intent = intent,
                steps = draft.steps,
                targetPackage = draft.targetPackage,
                source = TestCaseSource.RECORDED
            )
            val saved = testRepository.getCase(caseId)
                ?: return failure(toolCall, "CASE_SAVE_INCOMPLETE", "Saved case cannot be read back", JsonObject().apply {
                    addProperty("caseId", caseId)
                })
            val completeCase = caseJson(saved)
            directRecordingCoordinator.discardIfUnchanged(draft)
            ToolResult(toolCall.id, JsonObject().apply {
                addProperty("success", true)
                addProperty("caseId", caseId)
                add("case", completeCase)
                add("completedRecording", recordingStateJson(draft))
                add("recording", recordingStateJson(directRecordingCoordinator.state.value))
            }.toString())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure(
                toolCall,
                "CASE_SAVE_FAILED",
                error.message ?: "Unable to save recording",
                JsonObject().apply { add("recording", recordingStateJson(directRecordingCoordinator.state.value)) }
            )
        }
    }

    private suspend fun discardRecording(toolCall: ToolCall): ToolResult {
        val previous = directRecordingCoordinator.state.value
        if (!directRecordingCoordinator.discardAndAwait(previous)) {
            return failure(toolCall, "RECORDING_CHANGED", "Recording changed before it could be discarded")
        }
        return ToolResult(toolCall.id, JsonObject().apply {
            addProperty("success", true)
            addProperty("discarded", previous.isRecording || previous.hasDraft || previous.stoppedAtMs != null)
            add("recording", recordingStateJson(directRecordingCoordinator.state.value))
        }.toString())
    }

    private suspend fun listCases(toolCall: ToolCall): ToolResult {
        val keyword = toolCall.arguments.get("keyword")?.asString?.trim()
        val all = testRepository.getAllCases()
        val filtered = if (keyword.isNullOrBlank()) all
            else all.filter { it.name.contains(keyword, true) || it.intent.contains(keyword, true) }
        val arr = JsonArray()
        for (c in filtered) {
            val lastReport = testRepository.getReportsByCase(c.id).firstOrNull()
            arr.add(JsonObject().apply {
                addProperty("id", c.id)
                addProperty("name", c.name)
                addProperty("intent", c.intent)
                addProperty("steps", testRepository.getSteps(c.id).size)
                addProperty("lastStatus", lastReport?.status ?: "none")
            })
        }
        val obj = JsonObject().apply {
            addProperty("total", filtered.size)
            add("cases", arr)
        }
        return ToolResult(toolCall.id, obj.toString())
    }

    private suspend fun runCase(toolCall: ToolCall): ToolResult {
        if (directRecordingCoordinator.state.value.isRecording) {
            return failure(toolCall, "RECORDING_ACTIVE", "Stop or discard the active recording before executing a test")
        }
        val key = stringArg(toolCall, "case")
            ?: return failure(toolCall, "CASE_SELECTOR_REQUIRED", "case is required")
        val case = when (val selection = selectTestCase(testRepository.getAllCases(), key)) {
            is TestCaseSelection.Found -> selection.case
            TestCaseSelection.Missing -> return failure(
                toolCall,
                "TEST_CASE_NOT_FOUND",
                "no test case matching '$key'"
            )
            is TestCaseSelection.Ambiguous -> return failure(
                toolCall,
                "AMBIGUOUS_TEST_CASE",
                "multiple test cases match '$key'"
            )
        }
        return try {
            val options = parseReplayOptions(toolCall.arguments, listOf(case.id), singleCase = true)
            val runId = executionEngine.runSingleCase(case.id, includePostProcessing = false, options = options)
            val run = testRepository.getRun(runId)
            val reports = testRepository.getReportsByRun(runId)
            val report = reports.firstOrNull()
            val obj = JsonObject().apply {
                addProperty("caseId", case.id)
                addProperty("caseName", case.name)
                addProperty("reportId", report?.id)
                addProperty("runId", runId)
                addProperty("reportCount", reports.size)
                addProperty("status", run?.status ?: report?.status ?: "unknown")
                addProperty("passed", reports.sumOf { it.passedSteps }.takeIf { reports.isNotEmpty() } ?: report?.passedSteps ?: 0)
                addProperty("total", reports.sumOf { it.totalSteps }.takeIf { reports.isNotEmpty() } ?: report?.totalSteps ?: 0)
                addProperty("durationMs", run?.durationMs ?: report?.durationMs ?: 0)
                addProperty("errorMsg", run?.errorMsg ?: report?.errorMsg)
                addProperty("postProcessStatus", run?.postProcessStatus)
            }
            ToolResult(toolCall.id, obj.apply { addProperty("success", true) }.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure(toolCall, "TEST_CASE_EXECUTION_FAILED", "replay failed: ${e.message}")
        }
    }

    private suspend fun runAllCases(toolCall: ToolCall): ToolResult {
        if (directRecordingCoordinator.state.value.isRecording) {
            return failure(toolCall, "RECORDING_ACTIVE", "Stop or discard the active recording before executing tests")
        }
        val keyword = toolCall.arguments.get("keyword")?.asString?.trim()
        val all = testRepository.getAllCases()
        val targets = if (keyword.isNullOrBlank()) all
            else all.filter { it.name.contains(keyword, true) || it.intent.contains(keyword, true) }
        if (targets.isEmpty()) {
            return ToolResult(toolCall.id, JsonObject().apply {
                addProperty("suiteSize", 0)
                add("results", JsonArray())
                addProperty("summary", "no matching test cases")
            }.toString())
        }
        val reportIds = executionEngine.replayAll(targets.map { it.id })
        val reports = reportIds.mapNotNull { testRepository.getReport(it) }
        val results = JsonArray()
        var passed = 0
        for (target in targets) {
            val caseReports = reports.filter { it.caseId == target.id }
            val s = when {
                caseReports.isEmpty() -> "unknown"
                caseReports.all { it.status == "passed" } -> "passed"
                else -> "failed"
            }
            if (s == "passed") passed++
            results.add(JsonObject().apply {
                addProperty("caseId", target.id)
                addProperty("caseName", target.name)
                addProperty("reportId", caseReports.firstOrNull()?.id)
                add("reportIds", JsonArray().apply { caseReports.forEach { add(it.id) } })
                addProperty("reportCount", caseReports.size)
                addProperty("status", s)
                addProperty("passed", caseReports.sumOf { it.passedSteps })
                addProperty("total", caseReports.sumOf { it.totalSteps })
                addProperty("errorMsg", caseReports.firstOrNull { it.errorMsg != null }?.errorMsg)
            })
        }
        return ToolResult(toolCall.id, JsonObject().apply {
            addProperty("suiteSize", targets.size)
            addProperty("passedCases", passed)
            add("results", results)
            addProperty("summary", "$passed/${targets.size} cases passed")
        }.toString())
    }

    private fun caseJson(case: TestCaseEntity): JsonObject = JsonObject().apply {
        addProperty("success", true)
        addProperty("id", case.id)
        addProperty("name", case.name)
        addProperty("intent", case.intent)
        addProperty("targetPackage", case.targetPackage)
        addProperty("fingerprint", ReplayCaseFingerprint.of(case))
        addProperty("source", case.source)
        add(
            "parameterConfig",
            runCatching { JsonParser.parseString(case.parameterConfigJson) }.getOrElse { JsonObject() }
        )
        add(
            "steps",
            runCatching { JsonParser.parseString(case.stepsJson) }.getOrElse { JsonArray() }
        )
        addProperty("createdAt", case.createdAt)
        addProperty("updatedAt", case.updatedAt)
    }

    private fun recordingStateJson(state: DirectRecordingState): JsonObject = JsonObject().apply {
        addProperty("success", true)
        addProperty(
            "status",
            when {
                state.isRecording -> "recording"
                state.hasDraft -> "draft"
                else -> "idle"
            }
        )
        addProperty("isRecording", state.isRecording)
        addProperty("isPaused", state.isPaused)
        addProperty("hasDraft", state.hasDraft)
        addProperty("rawTouchMode", state.rawTouchMode)
        addProperty("recordingError", state.recordingError)
        addProperty("rawSkippedCount", state.rawSkippedCount)
        addProperty("unknownScrollCount", state.unknownScrollCount)
        addProperty("inputTooLong", state.inputTooLong)
        addProperty("startedAtMs", state.startedAtMs)
        addProperty("stoppedAtMs", state.stoppedAtMs)
        addProperty("targetPackage", state.targetPackage)
        addProperty("suggestedName", state.suggestedName)
        addProperty("suggestedIntent", state.suggestedIntent)
        addProperty("currentPackage", state.currentPackage)
        addProperty("stepCount", state.steps.size)
        add("steps", gson.toJsonTree(state.steps))
        addProperty("limitReached", state.limitReached)
        addProperty("testExecutionActive", directRecordingCoordinator.hasActiveExecution())
    }

    private fun failure(
        toolCall: ToolCall,
        errorCode: String,
        message: String,
        details: JsonObject? = null
    ): ToolResult = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", false)
            addProperty("errorCode", errorCode)
            addProperty("message", message)
            details?.let { add("details", it) }
        }.toString(),
        isError = true
    )

    private fun stringArg(toolCall: ToolCall, name: String): String? =
        toolCall.arguments.get(name)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun booleanArg(toolCall: ToolCall, name: String): Boolean? =
        toolCall.arguments.get(name)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean

    private fun objectSchema(properties: JsonObject, required: String? = null): JsonObject =
        JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
            required?.let { field -> add("required", JsonArray().apply { add(field) }) }
        }

    private fun stringParameter(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", description)
    }

    private fun booleanParameter(description: String): JsonObject = JsonObject().apply {
        addProperty("type", "boolean")
        addProperty("description", description)
    }

    private fun parseReplayOptions(args: JsonObject, caseIds: List<String>, singleCase: Boolean = false): ReplayOptions {
        val restart = args.get("restartApp")?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean) { "restartApp must be a boolean" }
            it.asBoolean
        }
        val fingerprints = if (singleCase) {
            args.get("caseFingerprint")?.let {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "caseFingerprint must be a string" }
                mapOf(caseIds.single() to it.asString)
            }.orEmpty()
        } else {
            args.get("caseFingerprints")?.let { item ->
                require(item.isJsonObject) { "caseFingerprints must be an object" }
                item.asJsonObject.entrySet().associate { (id, value) ->
                    require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Case fingerprints must be strings" }
                    id to value.asString
                }
            }.orEmpty()
        }
        val target = if (singleCase) args.get("targetPackage")?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "targetPackage must be a string" }
            it.asString
        } else null
        return ReplayOptions(restartApp = restart, caseFingerprints = fingerprints, targetPackageOverride = target)
    }

    private fun err(msg: String): String =
        JsonObject().apply { addProperty("success", false); addProperty("message", msg) }.toString()

    /** 压测 / 多用例合并报告入口：所有用例×迭代聚合成一份 TestRun。 */
    private suspend fun runTestPlan(toolCall: ToolCall): ToolResult {
        if (directRecordingCoordinator.state.value.isRecording) {
            return failure(toolCall, "RECORDING_ACTIVE", "Stop or discard the active recording before executing tests")
        }
        val args = toolCall.arguments
        val caseIdsArr = args.get("caseIds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return ToolResult(toolCall.id, err("caseIds is required"))
        val caseIds = caseIdsArr.mapNotNull { it.takeIf { it.isJsonPrimitive }?.asString }
        if (caseIds.isEmpty()) return ToolResult(toolCall.id, err("caseIds is empty"))
        val iterations = args.get("iterationsPerCase")?.takeIf { it.isJsonPrimitive }?.asInt
            ?.coerceAtLeast(1) ?: 1
        val runName = args.get("runName")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
        val parsedParameters = ReplayParameterSets.parse(args.get("parameterSets")?.toString().orEmpty())
        if (!parsedParameters.isSuccess) {
            return ToolResult(toolCall.id, err(parsedParameters.error ?: "invalid parameterSets"))
        }
        val parameterSets = parsedParameters.variants
        val resolvedParameterElement = args.get("resolvedCaseParameterSets")
        val resolvedParameterSets = resolvedParameterElement?.let {
            ReplayParameterSets.parseByCase(it.toString(), caseIds)
        }
        if (resolvedParameterSets != null && !resolvedParameterSets.isSuccess) {
            return ToolResult(
                toolCall.id,
                err(resolvedParameterSets.error ?: "invalid resolvedCaseParameterSets")
            )
        }
        val reuseParametersFromRunId = args.get("reuseParametersFromRunId")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val parameterInputCount = listOf(
            parameterSets.isNotEmpty(),
            resolvedParameterSets != null,
            reuseParametersFromRunId != null
        ).count { it }
        if (parameterInputCount > 1) {
            return ToolResult(
                toolCall.id,
                err("parameterSets, resolvedCaseParameterSets and reuseParametersFromRunId are mutually exclusive")
            )
        }
        return try {
            val options = parseReplayOptions(args, caseIds)
            val runId = when {
                resolvedParameterSets != null -> executionEngine.runCasesWithResolvedParameters(
                    caseIds,
                    iterations,
                    runName,
                    resolvedParameterSets.variantsByCase,
                    options
                )
                reuseParametersFromRunId != null -> {
                    val sourceRun = testRepository.getRun(reuseParametersFromRunId)
                        ?: return ToolResult(toolCall.id, err("source run not found: $reuseParametersFromRunId"))
                    val resolved = parseResolvedCaseParameters(sourceRun.intent, caseIds)
                    if (resolved.error != null) {
                        return ToolResult(toolCall.id, err("source run parameters unavailable: ${resolved.error}"))
                    }
                    executionEngine.runCasesWithResolvedParameters(caseIds, iterations, runName, resolved.caseParameters, options)
                }
                parameterSets.isEmpty() -> executionEngine.runCases(caseIds, iterations, runName, options)
                else -> executionEngine.runCasesParameterized(caseIds, iterations, runName, parameterSets, options)
            }
            val run = testRepository.getRun(runId)
            val runPlan = parseRunPlan(run?.intent.orEmpty())
            val variantExecutions = run?.totalIterations?.div(iterations.coerceAtLeast(1)) ?: caseIds.size
            val aggregatePerf = run?.aggregatePerf
            val aggregateLogcat = run?.aggregateLogcat
            val obj = JsonObject().apply {
                addProperty("runId", runId)
                addProperty("status", run?.status ?: "unknown")
                addProperty("totalCases", run?.totalCases ?: caseIds.size)
                addProperty("totalIterations", run?.totalIterations ?: caseIds.size * iterations)
                addProperty("passedIterations", run?.passedIterations ?: 0)
                addProperty("failedIterations", run?.failedIterations ?: 0)
                addProperty("durationMs", run?.durationMs ?: 0)
                addProperty("isStressTest", iterations > 1)
                addProperty("isParameterized", parameterSets.isNotEmpty() || variantExecutions > caseIds.size)
                addProperty("parameterSetCount", parameterSets.size)
                addProperty("parameterSource", runPlan?.get("parameterSource")?.asString ?: "unknown")
                addProperty("parameterVariantExecutions", variantExecutions)
                addProperty("reusedParametersFromRunId", reuseParametersFromRunId)
                runPlan?.get("caseVariants")?.takeIf { it.isJsonObject }?.let {
                    add("resolvedCaseParameterSets", it.deepCopy())
                }
                if (aggregatePerf != null) {
                    add("aggregatePerf", JsonObject().apply {
                        addProperty("sampleCount", aggregatePerf.sampleCount)
                        addProperty("appPssMbMean", aggregatePerf.appPssMbMean)
                        addProperty("appPssMbPeak", aggregatePerf.appPssMbPeak)
                        addProperty("appCpuPercentMean", aggregatePerf.appCpuPercentMean)
                        addProperty("appCpuPercentPeak", aggregatePerf.appCpuPercentPeak)
                        addProperty("fpsMean", aggregatePerf.fpsMean)
                        addProperty("fpsMin", aggregatePerf.fpsMin)
                        addProperty("jankyFramesTotal", aggregatePerf.jankyFramesTotal)
                    })
                }
                if (aggregateLogcat != null) {
                    add("aggregateLogcat", JsonObject().apply {
                        addProperty("totalLines", aggregateLogcat.totalLines)
                        addProperty("errorCount", aggregateLogcat.errorCount)
                        addProperty("warningCount", aggregateLogcat.warningCount)
                        addProperty("fatalCount", aggregateLogcat.fatalCount)
                        addProperty("crashCount", aggregateLogcat.crashes.size)
                        addProperty("anrCount", aggregateLogcat.anrs.size)
                    })
                }
            }
            ToolResult(toolCall.id, obj.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(toolCall.id, err("run_test_plan failed: ${e.message}"))
        }
    }

    private data class ResolvedCaseParameters(
        val caseParameters: Map<String, List<Map<String, String>>> = emptyMap(),
        val error: String? = null
    )

    private fun parseResolvedCaseParameters(intent: String, caseIds: List<String>): ResolvedCaseParameters {
        val plan = parseRunPlan(intent) ?: return ResolvedCaseParameters(error = "run has no structured parameter snapshot")
        val variants = plan.get("caseVariants")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return ResolvedCaseParameters(error = "run has no caseVariants")
        val parsed = ReplayParameterSets.parseByCase(variants.toString(), caseIds)
        return if (parsed.isSuccess) {
            ResolvedCaseParameters(parsed.variantsByCase)
        } else {
            ResolvedCaseParameters(error = parsed.error)
        }
    }

    private fun parseRunPlan(intent: String): JsonObject? = runCatching {
        JsonParser.parseString(intent).takeIf { it.isJsonObject }?.asJsonObject
    }.getOrNull()

    private companion object {
        const val MAX_CASE_NAME_LENGTH = 200
        const val MAX_CASE_INTENT_LENGTH = 2_000
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}

internal sealed interface TestCaseSelection {
    data class Found(val case: TestCaseEntity) : TestCaseSelection
    data class Ambiguous(val cases: List<TestCaseEntity>) : TestCaseSelection
    data object Missing : TestCaseSelection
}

internal fun selectTestCase(cases: List<TestCaseEntity>, selector: String): TestCaseSelection {
    val key = selector.trim()
    if (key.isEmpty()) return TestCaseSelection.Missing
    cases.firstOrNull { it.id == key }?.let { return TestCaseSelection.Found(it) }
    val matches = cases.filter {
        it.id.startsWith(key) || it.name.contains(key, ignoreCase = true) ||
            it.intent.contains(key, ignoreCase = true)
    }
    return when (matches.size) {
        0 -> TestCaseSelection.Missing
        1 -> TestCaseSelection.Found(matches.single())
        else -> TestCaseSelection.Ambiguous(matches)
    }
}
