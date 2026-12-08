package com.nikonconnect.app.notification

import com.nikonconnect.ptp.CameraAssetKind
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadLiveUpdateTest {
    @Test
    fun calculatesAndClampsOverallBatchPercentage() {
        assertEquals(25, update(transferred = 250, total = 1_000).percent)
        assertEquals(100, update(transferred = 1_500, total = 1_000).percent)
        assertEquals(0, update(transferred = -10, total = 1_000).percent)
        assertEquals(0, update(transferred = 10, total = 0).percent)
    }

    @Test
    fun capsuleShowsOnlySuccessfullySavedItemsNotTheActiveIndexOrBytes() {
        val receiving = update(1_000, 1_000)
        assertEquals(100, receiving.percent)
        assertEquals("0/2", receiving.shortCriticalText)
        assertEquals("1/2", receiving.copy(completedItems = 1).shortCriticalText)
        assertEquals("1/2", receiving.copy(currentItem = 2, completedItems = 1).shortCriticalText)
        assertEquals("2/2", receiving.copy(currentItem = 2, completedItems = 2).shortCriticalText)
    }

    @Test
    fun clampsCompletedCountsAndKeepsExactBatchCounts() {
        val state = update(0, 1_000)
        assertEquals("0/2", state.copy(completedItems = -1).shortCriticalText)
        assertEquals("2/2", state.copy(completedItems = 3).shortCriticalText)
        assertEquals("0/0", state.copy(totalItems = 0).shortCriticalText)
        assertEquals("0/0", state.copy(totalItems = -1).shortCriticalText)
        assertEquals("8/20", state.copy(totalItems = 20, completedItems = 8).shortCriticalText)
        assertEquals("100/200", state.copy(totalItems = 200, completedItems = 100).shortCriticalText)
    }

    @Test
    fun expandedCardRetainsBatchPercentageCurrentItemAndFormat() {
        val raw = update(420, 1_000).copy(currentItem = 3, totalItems = 20, completedItems = 2)
        assertEquals("正在导入照片 · 42%", raw.notificationTitle)
        assertEquals("第 3 / 20 张 · RAW", raw.notificationSubText)
        assertEquals("DSC_0001.NEF", raw.fileName)
        assertEquals("第 3 / 20 张 · JPEG", raw.copy(assetKind = CameraAssetKind.JPEG).notificationSubText)
        assertEquals("第 3 / 20 张 · 文件", raw.copy(assetKind = null).notificationSubText)
    }

    private fun update(transferred: Long, total: Long) = DownloadLiveUpdate(
        fileName = "DSC_0001.NEF",
        currentItem = 1,
        totalItems = 2,
        completedItems = 0,
        assetKind = CameraAssetKind.RAW,
        transferredBytes = transferred,
        totalBytes = total,
    )
}
