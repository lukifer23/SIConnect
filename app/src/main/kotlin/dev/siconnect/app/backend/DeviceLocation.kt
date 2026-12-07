package dev.siconnect.app.backend

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import dev.siconnect.core.CapabilityException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.json.*

/** One bounded native fix. Never substitutes a configured forecast point for the phone. */
class DeviceLocation(private val context: Context) {
    fun permitted() = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED ||
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED

    /** "Allow all the time". Without it Android hands a background app no fix at all. */
    fun backgroundAllowed() = context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)==PackageManager.PERMISSION_GRANTED
    private fun visible(): Boolean {
        val state=android.app.ActivityManager.RunningAppProcessInfo().also(android.app.ActivityManager::getMyMemoryState)
        return state.importance<=android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE &&
            state.importance!=android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
    }
    /** Why no fix arrived, naming only steps that help. Agents must not open SIConnect on the owner's screen to get one. */
    private fun noFix(): CapabilityException =
        if(!backgroundAllowed() && !visible()) CapabilityException("LOCATION_BACKGROUND_NOT_ALLOWED",
            "Android gives SIConnect location only while it is open, and it is running in the background. The owner can choose Allow all the time under Android Settings → Apps → SIConnect → Permissions → Location. Do not open SIConnect on the owner's screen to work around this; ask the owner, or supply explicit origin coordinates.")
        else CapabilityException("LOCATION_UNAVAILABLE","No fresh non-mock fix within the time limit. Location may be weak indoors; try again later or supply explicit origin coordinates.")

    suspend fun current(): JsonObject {
        if(!permitted()) throw CapabilityException("LOCATION_PERMISSION_REQUIRED","Allow location in SIConnect Settings, or supply explicit route origin coordinates")
        val manager=context.getSystemService(LocationManager::class.java)
        if(!manager.isLocationEnabled) throw CapabilityException("LOCATION_DISABLED","Enable Android location services")
        val fine=context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED
        val providers=listOf(LocationManager.FUSED_PROVIDER,LocationManager.NETWORK_PROVIDER,LocationManager.GPS_PROVIDER)
            .filter { manager.allProviders.contains(it) && manager.isProviderEnabled(it) && (fine || it!=LocationManager.GPS_PROVIDER) }
        if(providers.isEmpty()) throw CapabilityException("LOCATION_UNAVAILABLE","No enabled location provider; enable location or supply origin coordinates")
        val fix=withTimeoutOrNull(20_000) {
            var found: Location?=null
            for(provider in providers) {
                val result=withTimeoutOrNull(6_000) {
                    suspendCancellableCoroutine<Location?> { continuation ->
                        val signal=CancellationSignal()
                        continuation.invokeOnCancellation {signal.cancel()}
                        try { manager.getCurrentLocation(provider,signal,context.mainExecutor) {location -> continuation.resume(location)} }
                        catch(e:SecurityException) {continuation.resumeWithException(noFix())}
                    }
                }
                if(result!=null && !result.isMock && result.hasAccuracy() && result.accuracy.isFinite() && result.accuracy>=0 && ageMs(result) in 0..120_000) {found=result;break}
            }
            found
        } ?: throw noFix()
        return buildJsonObject {
            put("latitude",fix.latitude);put("longitude",fix.longitude);put("accuracyMeters",fix.accuracy)
            put("capturedAtMs",fix.time);put("ageMs",ageMs(fix));put("observedAtMs",System.currentTimeMillis())
            put("source","ANDROID_CURRENT_LOCATION");put("precision",if(fine) "PRECISE_PERMISSION" else "APPROXIMATE_PERMISSION")
            put("mock",false)
        }
    }

    private fun ageMs(location: Location)=(SystemClock.elapsedRealtimeNanos()-location.elapsedRealtimeNanos)/1_000_000
}
