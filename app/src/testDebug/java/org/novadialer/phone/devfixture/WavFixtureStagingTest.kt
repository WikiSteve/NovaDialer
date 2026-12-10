package org.novadialer.phone.devfixture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** JVM tests for the debug WAV fixture staging logic. Synthetic WAVs only; no device/Core. */
class WavFixtureStagingTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FakeTarget : WavCoreTarget {
        val calls = mutableListOf<String>()
        override fun setUseFiles(enabled: Boolean) { calls += "useFiles=$enabled" }
        override fun setPlayFile(path: String) { calls += "play=$path" }
        override fun setRecordFile(path: String) { calls += "record=$path" }
    }

    /** Records each attempted setter, then throws [failure] when [failStage] is attempted. */
    private class FailingTarget(
        private val failStage: String,
        private val failure: Throwable
    ) : WavCoreTarget {
        val calls = mutableListOf<String>()
        private fun record(call: String, stage: String) {
            calls += call
            if (stage == failStage) throw failure
        }
        override fun setUseFiles(enabled: Boolean) = record("useFiles=$enabled", "setUseFiles")
        override fun setPlayFile(path: String) = record("play=$path", "setPlayFile")
        override fun setRecordFile(path: String) = record("record=$path", "setRecordFile")
    }

    private fun wav(channels: Int = 1, sampleRate: Int = 8000, frames: Int = 8000, bits: Int = 16): ByteArray {
        val dataBytes = frames * channels * (bits / 8)
        val out = java.io.ByteArrayOutputStream()
        fun le16(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        fun le32(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF); out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF) }
        out.write("RIFF".toByteArray()); le32(36 + dataBytes); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); le32(16); le16(1); le16(channels); le32(sampleRate)
        le32(sampleRate * channels * bits / 8); le16(channels * bits / 8); le16(bits)
        out.write("data".toByteArray()); le32(dataBytes); out.write(ByteArray(dataBytes))
        return out.toByteArray()
    }

    private fun stage(vararg files: Pair<String, ByteArray>): File {
        val dir = File(temp.root, WavFixtureStaging.STAGING_DIR_NAME).apply { mkdirs() }
        files.forEach { (name, bytes) -> File(dir, name).writeBytes(bytes) }
        return temp.root
    }

    private fun validStaging(): File = stage(
        WavFixtureStaging.MANIFEST_NAME to WavFixtureStaging.MANIFEST_CONTENT.toByteArray(),
        WavFixtureStaging.INPUT_NAME to wav()
    )

    @Test fun absentStagingIsNoFixtureAndTouchesNothing() {
        val target = FakeTarget()
        assertEquals(WavStageResult.NoFixture, WavFixtureStaging.applyStaged(temp.root, target))
        assertTrue(target.calls.isEmpty())
    }

    @Test fun validFixtureAppliesInOrderAndIsOneUse() {
        val root = validStaging()
        File(root, WavFixtureStaging.RECORD_FILE_NAME).writeBytes(byteArrayOf(9)) // stale
        val target = FakeTarget()
        val result = WavFixtureStaging.applyStaged(root, target)
        assertEquals(WavStageResult.Applied(1000L), result)
        assertEquals(3, target.calls.size)
        assertTrue(target.calls[0].startsWith("play="))
        assertTrue(target.calls[1].startsWith("record="))
        assertEquals("useFiles=true", target.calls[2])
        assertTrue(File(root, WavFixtureStaging.PLAY_FILE_NAME).exists())
        assertFalse(File(root, WavFixtureStaging.RECORD_FILE_NAME).exists())
        assertFalse(File(root, WavFixtureStaging.STAGING_DIR_NAME).exists())
        val second = FakeTarget()
        assertEquals(WavStageResult.NoFixture, WavFixtureStaging.applyStaged(root, second))
        assertTrue(second.calls.isEmpty())
    }

    private fun rejected(filesDir: File) {
        val target = FakeTarget()
        val result = WavFixtureStaging.applyStaged(filesDir, target)
        assertTrue("expected Rejected, was $result", result is WavStageResult.Rejected)
        assertTrue(target.calls.isEmpty())
        assertFalse(File(filesDir, WavFixtureStaging.STAGING_DIR_NAME).exists())
    }

    @Test fun stereoIsRejectedFailClosed() {
        stage(
            WavFixtureStaging.MANIFEST_NAME to WavFixtureStaging.MANIFEST_CONTENT.toByteArray(),
            WavFixtureStaging.INPUT_NAME to wav(channels = 2)
        ); rejected(temp.root)
    }

    @Test fun truncatedWavIsRejectedFailClosed() {
        stage(
            WavFixtureStaging.MANIFEST_NAME to WavFixtureStaging.MANIFEST_CONTENT.toByteArray(),
            WavFixtureStaging.INPUT_NAME to wav(frames = 2000).copyOf(100)
        ); rejected(temp.root)
    }

    @Test fun partialStagingWithoutManifestIsRejected() {
        stage(WavFixtureStaging.INPUT_NAME to wav()); rejected(temp.root)
    }

    @Test fun wrongSampleRateIsRejected() {
        stage(
            WavFixtureStaging.MANIFEST_NAME to WavFixtureStaging.MANIFEST_CONTENT.toByteArray(),
            WavFixtureStaging.INPUT_NAME to wav(sampleRate = 16000)
        ); rejected(temp.root)
    }
    private fun stageInput(input: ByteArray): File = stage(
        WavFixtureStaging.MANIFEST_NAME to WavFixtureStaging.MANIFEST_CONTENT.toByteArray(),
        WavFixtureStaging.INPUT_NAME to input
    )

    private fun ByteArray.putLe32(offset: Int, value: Int) {
        repeat(4) { this[offset + it] = (value shr (8 * it)).toByte() }
    }

    private fun insertChunk(input: ByteArray, offset: Int, id: String, byteCount: Int): ByteArray {
        val chunk = ByteArray(8 + byteCount + byteCount % 2)
        id.toByteArray(Charsets.US_ASCII).copyInto(chunk)
        chunk.putLe32(4, byteCount)
        return (input.copyOfRange(0, offset) + chunk + input.copyOfRange(offset, input.size))
            .apply { putLe32(4, size - 8) }
    }

    @Test fun oddListChunkIsRejectedFailClosed() {
        rejected(stageInput(insertChunk(wav(), 36, "LIST", 5)))
    }

    @Test fun evenListChunkRemainsPlayable() {
        val target = FakeTarget()
        val root = stageInput(insertChunk(wav(), 36, "LIST", 6))
        assertEquals(WavStageResult.Applied(1000L), WavFixtureStaging.applyStaged(root, target))
        assertEquals("useFiles=true", target.calls.last())
    }

    @Test fun fmtMustBeFirstAndUnique() {
        rejected(stageInput(insertChunk(wav(), 12, "JUNK", 2)))
        rejected(stageInput(insertChunk(wav(), 36, "fmt ", 16)))
    }

    @Test fun dataMustBeLastAndFrameAligned() {
        val canonical = wav()
        rejected(stageInput(insertChunk(canonical, canonical.size, "LIST", 6)))
        val partialFrame = canonical.copyOf(canonical.size - 1).apply {
            putLe32(4, size - 8)
            putLe32(40, size - 44)
        }
        rejected(stageInput(partialFrame))
    }

    @Test fun inconsistentHeaderFieldsAreRejected() {
        val canonical = wav()
        rejected(stageInput(canonical.copyOf().apply { putLe32(4, size - 9) }))
        rejected(stageInput(canonical.copyOf().apply { putLe32(28, 8000) }))
        rejected(stageInput(canonical.copyOf().apply { this[32] = 1 }))
    }

    @Test fun nativeChunkScanLimitIsEnforced() {
        val input = (1..29).fold(wav()) { wav, _ -> insertChunk(wav, 36, "JUNK", 2) }
        val target = FakeTarget()
        assertEquals(WavStageResult.Applied(1000L), WavFixtureStaging.applyStaged(stageInput(input), target))
        rejected(stageInput(insertChunk(input, 36, "JUNK", 2)))
    }

    @Test fun undeletableStaleRecordTargetIsRejectedBeforeMovingInputOrCallingSetters() {
        val root = validStaging()
        val previousPlayBytes = byteArrayOf(7, 8, 9)
        File(root, WavFixtureStaging.PLAY_FILE_NAME).writeBytes(previousPlayBytes)
        val recordDir = File(root, WavFixtureStaging.RECORD_FILE_NAME).apply { mkdirs() }
        val previousEvidence = File(recordDir, "previous-evidence.bin")
        val previousEvidenceBytes = byteArrayOf(1, 2, 3)
        previousEvidence.writeBytes(previousEvidenceBytes)
        val target = FakeTarget()
        val result = WavFixtureStaging.applyStaged(root, target)
        assertTrue("expected Rejected, was $result", result is WavStageResult.Rejected)
        assertTrue(target.calls.isEmpty())
        assertFalse(File(root, WavFixtureStaging.STAGING_DIR_NAME).exists())
        assertTrue(previousEvidence.exists())
        assertTrue(previousEvidence.readBytes().contentEquals(previousEvidenceBytes))
        assertTrue(File(root, WavFixtureStaging.PLAY_FILE_NAME).readBytes().contentEquals(previousPlayBytes))
    }

    @Test fun setterFailureAtPlayFileIsApplyFailedAndNoLaterSetterCalled() {
        val root = validStaging()
        val target = FailingTarget("setPlayFile", IllegalStateException("synthetic setter failure"))
        val result = WavFixtureStaging.applyStaged(root, target)
        assertEquals(
            WavStageResult.ApplyFailed("setPlayFile", "IllegalStateException"),
            result
        )
        assertEquals(1, target.calls.size)
        assertTrue(target.calls[0].startsWith("play="))
        assertFalse(File(root, WavFixtureStaging.STAGING_DIR_NAME).exists())
        assertTrue(File(root, WavFixtureStaging.PLAY_FILE_NAME).exists())
    }

    @Test fun setterFailureAtRecordFileIsApplyFailedAndUseFilesNotCalled() {
        val root = validStaging()
        val target = FailingTarget("setRecordFile", IllegalStateException("synthetic setter failure"))
        val result = WavFixtureStaging.applyStaged(root, target)
        assertEquals(
            WavStageResult.ApplyFailed("setRecordFile", "IllegalStateException"),
            result
        )
        assertEquals(2, target.calls.size)
        assertTrue(target.calls[0].startsWith("play="))
        assertTrue(target.calls[1].startsWith("record="))
        assertFalse(target.calls.any { it.startsWith("useFiles=") })
    }

    @Test fun setterFailureAtUseFilesIsApplyFailedAfterEarlierSettersInOrder() {
        val root = validStaging()
        val target = FailingTarget("setUseFiles", IllegalStateException("synthetic setter failure"))
        val result = WavFixtureStaging.applyStaged(root, target)
        assertEquals(
            WavStageResult.ApplyFailed("setUseFiles", "IllegalStateException"),
            result
        )
        assertEquals(3, target.calls.size)
        assertTrue(target.calls[0].startsWith("play="))
        assertTrue(target.calls[1].startsWith("record="))
        assertEquals("useFiles=true", target.calls[2])
    }

    @Test fun fatalErrorFromSetterPropagatesAndNoLaterSetterCalled() {
        val root = validStaging()
        val target = FailingTarget("setPlayFile", AssertionError("synthetic fatal error"))
        assertThrows(AssertionError::class.java) {
            WavFixtureStaging.applyStaged(root, target)
        }
        assertEquals(1, target.calls.size)
        assertTrue(target.calls[0].startsWith("play="))
    }
}
