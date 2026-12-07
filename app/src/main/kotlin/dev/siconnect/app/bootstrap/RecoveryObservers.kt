package dev.siconnect.app.bootstrap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Optional listeners that let saved backend recovery react to the owner restoring Wireless debugging,
 * a Wi-Fi change or a lost Binder. Each is registered at most once, however often recovery is enabled
 * or retried. Android may refuse one (for example too many network callbacks): that refusal is kept for
 * the Recovery screen and retried on the next request, and never escapes into startup. A partial set
 * keeps the listeners that did register.
 */
class RecoveryObservers {
    private val active=linkedMapOf<String,()->Unit>()
    private val failed=MutableStateFlow<Map<String,String>>(emptyMap())
    /** Listener name to the refusal's exception class, for listeners Android did not accept. */
    val failures:StateFlow<Map<String,String>> get()=failed

    /** [register] returns how to undo the registration. */
    @Synchronized fun ensure(name:String,register:()->(()->Unit)) {
        if(name in active) return
        try {active[name]=register();failed.update {it-name}}
        catch(e:Exception) {failed.update {it+(name to e.javaClass.simpleName)}}
    }
    @Synchronized fun clear() {
        active.values.forEach {runCatching {it()}}
        active.clear();failed.value=emptyMap()
    }
    @Synchronized fun registered():Set<String> = active.keys.toSet()

    companion object {
        const val BACKEND="BACKEND_BINDER"
        const val WIRELESS_DEBUGGING_SETTING="WIRELESS_DEBUGGING_SETTING"
        const val WIFI_NETWORK="WIFI_NETWORK"
    }
}
