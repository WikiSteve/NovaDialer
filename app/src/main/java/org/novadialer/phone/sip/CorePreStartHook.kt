package org.novadialer.phone.sip

import org.linphone.core.Core

/**
 * Runs [installer], if set, against a newly created [Core] immediately
 * before it is started. Nothing in release builds sets [installer] (the
 * only code that does lives in `src/debug`), so [apply] is a no-op there.
 * Exceptions thrown by the installer are not caught here.
 */
internal object CorePreStartHook {

    @Volatile
    var installer: ((Core) -> Unit)? = null

    fun apply(core: Core) {
        installer?.invoke(core)
    }
}
