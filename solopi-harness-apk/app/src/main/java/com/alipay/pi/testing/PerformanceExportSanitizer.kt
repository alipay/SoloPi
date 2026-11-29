package com.alipay.pi.testing

import com.alipay.pi.data.model.PerformanceSnapshot

/** JSON cannot represent NaN or infinity; preserve all finite measurements, including zero. */
internal object PerformanceExportSanitizer {
    fun sanitize(sample: PerformanceSnapshot): PerformanceSnapshot = sample.copy(
        frameActivity = PerformanceCollector.safeFrameActivity(sample.frameActivity),
        appPssMb = sample.appPssMb.finiteOrNull(),
        appPrivateDirtyMb = sample.appPrivateDirtyMb.finiteOrNull(),
        processVmSizeMb = sample.processVmSizeMb.finiteOrNull(),
        processVmRssMb = sample.processVmRssMb.finiteOrNull(),
        appCpuPercent = sample.appCpuPercent.finiteOrNull(),
        totalCpuPercent = sample.totalCpuPercent.finiteOrNull(),
        windowMaxFrameMs = sample.windowMaxFrameMs.finiteOrNull(),
        windowJankPercent = sample.windowJankPercent.finiteOrNull(),
        legacyJankPercent = sample.legacyJankPercent.finiteOrNull(),
        rxSpeedKbS = sample.rxSpeedKbS.finiteOrNull(),
        txSpeedKbS = sample.txSpeedKbS.finiteOrNull(),
        appUidRxSpeedKbS = sample.appUidRxSpeedKbS.finiteOrNull(),
        appUidTxSpeedKbS = sample.appUidTxSpeedKbS.finiteOrNull(),
        batteryCurrentMa = sample.batteryCurrentMa.finiteOrNull(),
        batteryPowerMw = sample.batteryPowerMw.finiteOrNull(),
        batteryTemperatureC = sample.batteryTemperatureC.finiteOrNull(),
        cpuTemperatureC = sample.cpuTemperatureC.finiteOrNull(),
        processes = sample.processes?.map { process ->
            process.copy(
                cpuPercent = process.cpuPercent.finiteOrNull(),
                cpuDeviceSharePercent = process.cpuDeviceSharePercent.finiteOrNull(),
                cpuDeviceShareWithChildrenPercent = process.cpuDeviceShareWithChildrenPercent.finiteOrNull(),
                wlanNamespaceRxKb = process.wlanNamespaceRxKb.finiteOrNull(),
                wlanNamespaceTxKb = process.wlanNamespaceTxKb.finiteOrNull(),
                wlanNamespaceRxKbS = process.wlanNamespaceRxKbS.finiteOrNull(),
                wlanNamespaceTxKbS = process.wlanNamespaceTxKbS.finiteOrNull(),
                pssMb = process.pssMb.finiteOrNull(),
                privateDirtyMb = process.privateDirtyMb.finiteOrNull(),
                vmSizeMb = process.vmSizeMb.finiteOrNull(),
                vmRssMb = process.vmRssMb.finiteOrNull()
            )
        }
    )

    private fun Float?.finiteOrNull(): Float? = this?.takeIf { it.isFinite() }
}
