package com.alipay.pi.debug

import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.testing.TestExecutionEngine
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.workflow.agent.AgentWorkflowCoordinator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Debug-only access to application-owned dependencies for device tests. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PhoneGateTestEntryPoint {
    fun gate(): TestOperationGate
    fun registry(): SkillRegistry
    fun agent(): AgentWorkflowCoordinator
    fun engine(): TestExecutionEngine
    fun tests(): TestRepository
    fun database(): AppDatabase
    fun recording(): com.alipay.pi.testing.DirectRecordingCoordinator
    fun soloPiSettings(): com.alipay.pi.data.repository.SoloPiSettingsRepository
    fun workflow(): com.alipay.pi.workflow.SoloPiWorkflowRouter
    fun history(): com.alipay.pi.testing.HistoryWorkflowCoordinator
    fun screenRecordings(): com.alipay.pi.data.repository.ScreenRecordingRepository
    fun screenRecordingConsent(): com.alipay.pi.testing.ScreenRecordingConsentCoordinator
    fun screenRecordingAnalyzer(): com.alipay.pi.testing.ScreenRecordingAnalyzer
    fun performancePreview(): com.alipay.pi.testing.PerformancePreviewStatus
    fun performanceSessions(): com.alipay.pi.data.repository.PerformanceSessionRepository
    fun performanceStress(): com.alipay.pi.testing.PerformanceStressController
}
