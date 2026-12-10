package org.novadialer.phone.devfixture

import java.io.File
import java.io.RandomAccessFile

/** Minimal Core surface the WAV fixture needs; adapted to the real Core in debug. */
interface WavCoreTarget {
    fun setUseFiles(enabled: Boolean)
    fun setPlayFile(path: String)
    fun setRecordFile(path: String)
}

sealed interface WavStageResult {
    data object NoFixture : WavStageResult
    data class Applied(val durationMs: Long) : WavStageResult

    /** Preflight failed before any setter was called; the target is untouched. */
    data class Rejected(val reason: String) : WavStageResult

    /**
     * A Core setter threw during the apply phase ([stage] is the failing
     * setter). Setters before [stage] may have taken effect, so the Core
     * may be partially configured; no later setter is called and no
     * fallback (e.g. to microphone/`useFiles=false`) is attempted here.
     * Fatal [Error]s are not converted to this result; they propagate.
     */
    data class ApplyFailed(val stage: String, val reason: String) : WavStageResult
}

/**
 * Pure-JVM staging/validation for the debug WAV fixture (no Android, no SDK),
 * so it is host-testable under `testDebug`.
 *
 * Staging contract (via `adb shell run-as` on a debuggable install):
 *   filesDir/dev_wav_fixture/manifest.txt  containing exactly `wav-fixture-v1`
 *   filesDir/dev_wav_fixture/input.wav     PCM16 mono 8000 Hz WAV (fmt first, data last, even-sized chunks)
 * One-use and fail-closed: any present-but-invalid/partial staging is
 * consumed (deleted) and the target is never touched; an absent staging
 * dir is [WavStageResult.NoFixture] and also touches nothing. On success
 * any stale `wav_fixture_record.wav` is removed first -- if it cannot be
 * removed, staging is consumed and neither the play file nor any Core
 * setter is touched -- the validated input is then moved into place and
 * only then are the Core setters called (play, record, useFiles last).
 * Failures before that point are [WavStageResult.Rejected] (no setter
 * called); a setter throwing during the apply phase is
 * [WavStageResult.ApplyFailed] instead, with no later setter called.
 *
 * Lifetime: staging is consumed on first apply, but the setters configure
 * only the Core passed in, so the fixture applies per Core. The record
 * output is deleted once, before those setters, and is not truncated per
 * call: recording on the same Core can append across calls. Grade only
 * the suffix recorded since the call under test began, or stage a fresh
 * fixture for a new Core.
 */
object WavFixtureStaging {

    const val STAGING_DIR_NAME = "dev_wav_fixture"
    const val MANIFEST_NAME = "manifest.txt"
    const val MANIFEST_CONTENT = "wav-fixture-v1"
    const val INPUT_NAME = "input.wav"
    const val PLAY_FILE_NAME = "wav_fixture_play.wav"
    const val RECORD_FILE_NAME = "wav_fixture_record.wav"

    private const val REQUIRED_SAMPLE_RATE = 8000
    private const val PCM_FRAME_BYTES = 2
    private const val PLAYER_CHUNK_SCAN_LIMIT = 30
    private const val MIN_DURATION_MS = 100L
    private const val MAX_DURATION_MS = 600_000L
    private const val MAX_WAV_BYTES = 64L * 1024 * 1024

    fun applyStaged(filesDir: File, target: WavCoreTarget): WavStageResult {
        val stagingDir = File(filesDir, STAGING_DIR_NAME)
        if (!stagingDir.isDirectory) return WavStageResult.NoFixture
        val durationMs: Long
        val playFile: File
        val recordFile: File
        try {
            val manifest = File(stagingDir, MANIFEST_NAME)
            val input = File(stagingDir, INPUT_NAME)
            if (!manifest.isFile || manifest.readText().trim() != MANIFEST_CONTENT) {
                return reject(stagingDir, "wav fixture manifest missing or invalid")
            }
            if (!input.isFile) return reject(stagingDir, "wav fixture input missing")
            durationMs = validateWav(input)
                ?: return reject(stagingDir, "wav fixture input is not player-compatible PCM16 mono 8000Hz WAV")
            playFile = File(filesDir, PLAY_FILE_NAME)
            recordFile = File(filesDir, RECORD_FILE_NAME)
            if (recordFile.exists() && !recordFile.delete()) {
                return reject(stagingDir, "could not remove previous wav record file")
            }
            if (playFile.exists() && !playFile.delete()) {
                return reject(stagingDir, "could not replace previous wav play file")
            }
            if (!input.renameTo(playFile)) {
                return reject(stagingDir, "could not move wav fixture input into place")
            }
            consumeStaging(stagingDir)
        } catch (e: Exception) {
            return reject(stagingDir, "wav fixture failed: ${e.javaClass.simpleName}")
        }
        applySetter("setPlayFile") { target.setPlayFile(playFile.absolutePath) }?.let { return it }
        applySetter("setRecordFile") { target.setRecordFile(recordFile.absolutePath) }?.let { return it }
        applySetter("setUseFiles") { target.setUseFiles(true) }?.let { return it }
        return WavStageResult.Applied(durationMs)
    }

    private fun applySetter(stage: String, setter: () -> Unit): WavStageResult.ApplyFailed? =
        try {
            setter()
            null
        } catch (e: Exception) {
            WavStageResult.ApplyFailed(stage, e.javaClass.simpleName)
        }

    private fun reject(stagingDir: File, reason: String): WavStageResult.Rejected {
        consumeStaging(stagingDir)
        return WavStageResult.Rejected(reason)
    }

    private fun consumeStaging(stagingDir: File) {
        runCatching { stagingDir.deleteRecursively() }
    }

    /** Returns duration in ms, or null if not a well-formed PCM16 mono 8000 Hz WAV. */
    internal fun validateWav(file: File): Long? {
        val size = file.length()
        if (size < 44 || size > MAX_WAV_BYTES) return null
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            raf.readFully(header)
            if (chunkId(header) != "RIFF" || u32le(header, 4) != size - 8 ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) return null

            val chunk = ByteArray(8)
            raf.readFully(chunk)
            val fmtSize = u32le(chunk, 4)
            if (chunkId(chunk) != "fmt " || fmtSize < 16 || fmtSize % 2 != 0L ||
                fmtSize > size - raf.filePointer
            ) return null
            val fmtEnd = raf.filePointer + fmtSize
            val fmt = ByteArray(16)
            raf.readFully(fmt)
            if (u16le(fmt, 0) != 1 || u16le(fmt, 2) != 1 ||
                u32le(fmt, 4) != REQUIRED_SAMPLE_RATE.toLong() ||
                u32le(fmt, 8) != REQUIRED_SAMPLE_RATE.toLong() * PCM_FRAME_BYTES ||
                u16le(fmt, 12) != PCM_FRAME_BYTES || u16le(fmt, 14) != 16
            ) return null
            raf.seek(fmtEnd)

            // The pinned native player skips chunks without RIFF padding, scans at most
            // 30 chunk headers, and reads PCM through EOF. Reject layouts it cannot play.
            repeat(PLAYER_CHUNK_SCAN_LIMIT) {
                if (size - raf.filePointer < chunk.size) return null
                raf.readFully(chunk)
                val id = chunkId(chunk)
                val chunkSize = u32le(chunk, 4)
                val remaining = size - raf.filePointer
                if (id == "fmt " || chunkSize > remaining || chunkSize % 2 != 0L) return null
                if (id == "data") {
                    if (chunkSize != remaining) return null
                    val durationMs = chunkSize * 1000L / (REQUIRED_SAMPLE_RATE * PCM_FRAME_BYTES)
                    return durationMs.takeIf { it in MIN_DURATION_MS..MAX_DURATION_MS }
                }
                raf.seek(raf.filePointer + chunkSize)
            }
            return null
        }
    }

    private fun chunkId(bytes: ByteArray): String = String(bytes, 0, 4, Charsets.US_ASCII)

    private fun u16le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
}
