package org.novadialer.phone.devfixture

import android.content.Context
import android.util.Log
import org.linphone.core.Core
import org.novadialer.phone.sip.CorePreStartHook

/**
 * Debug-only adapter: registers the WAV staging pass with the conditional
 * pre-start hook. This class exists only in `src/debug`; release builds
 * never compile it and never set [CorePreStartHook.installer].
 *
 * The fixture is consumed on first apply and configures only the Core it
 * is applied to (per Core); see [WavFixtureStaging] for record-output
 * lifetime across calls on the same Core.
 */
object WavFixture {

    private const val TAG = "NovaDevFixture"

    fun register(context: Context) {
        val filesDir = context.applicationContext.filesDir
        CorePreStartHook.installer = { core -> applyTo(core, filesDir) }
    }

    internal fun applyTo(core: Core, filesDir: java.io.File) {
        val target = object : WavCoreTarget {
            override fun setUseFiles(enabled: Boolean) = core.setUseFiles(enabled)
            override fun setPlayFile(path: String) = core.setPlayFile(path)
            override fun setRecordFile(path: String) = core.setRecordFile(path)
        }
        when (val result = WavFixtureStaging.applyStaged(filesDir, target)) {
            WavStageResult.NoFixture -> Unit
            is WavStageResult.Applied ->
                Log.i(TAG, "WAV fixture applied (${result.durationMs}ms play file)")
            is WavStageResult.Rejected ->
                Log.w(TAG, "WAV fixture rejected: ${result.reason}")
            is WavStageResult.ApplyFailed ->
                Log.e(
                    TAG,
                    "WAV fixture apply failed at ${result.stage}: ${result.reason}; " +
                        "partial Core configuration possible, no fallback attempted"
                )
        }
    }
}
