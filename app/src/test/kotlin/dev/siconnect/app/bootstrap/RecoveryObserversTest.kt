package dev.siconnect.app.bootstrap

import org.junit.Assert.*
import org.junit.Test

class RecoveryObserversTest {
    private val registrations=mutableMapOf<String,Int>()
    private val removals=mutableMapOf<String,Int>()
    private var refuse=setOf<String>()
    private fun register(o:RecoveryObservers,name:String)=o.ensure(name) {
        if(name in refuse) throw RuntimeException("refused") // as Android's TooManyRequestsException would
        registrations.merge(name,1,Int::plus);{removals.merge(name,1,Int::plus);Unit}
    }
    private fun all(o:RecoveryObservers)=listOf(RecoveryObservers.BACKEND,RecoveryObservers.WIRELESS_DEBUGGING_SETTING,RecoveryObservers.WIFI_NETWORK).forEach {register(o,it)}

    @Test fun aRefusedListenerIsRecordedNotThrownAndTheOthersStayRegisteredOnce() {
        val o=RecoveryObservers()
        refuse=setOf(RecoveryObservers.WIFI_NETWORK)
        all(o)
        assertEquals(setOf(RecoveryObservers.BACKEND,RecoveryObservers.WIRELESS_DEBUGGING_SETTING),o.registered())
        assertEquals(mapOf(RecoveryObservers.WIFI_NETWORK to "RuntimeException"),o.failures.value)
        // A later retry adds only the missing listener and clears its refusal.
        refuse=emptySet();all(o);all(o)
        assertEquals(3,o.registered().size)
        assertTrue(o.failures.value.isEmpty())
        assertEquals(mapOf(RecoveryObservers.BACKEND to 1,RecoveryObservers.WIRELESS_DEBUGGING_SETTING to 1,RecoveryObservers.WIFI_NETWORK to 1),registrations)
    }

    @Test fun repeatedEnableAndDisableNeverDuplicatesOrLeaksListeners() {
        val o=RecoveryObservers()
        repeat(5) {all(o);all(o);o.clear()}
        assertTrue(o.registered().isEmpty())
        assertEquals(registrations,removals)
        assertTrue(registrations.values.all {it==5})
    }

    @Test fun aRegistrationThatReentersBeforeItCompletesIsNotDuplicated() {
        val o=RecoveryObservers();var inner=0
        o.ensure(RecoveryObservers.BACKEND) {{}}
        o.ensure(RecoveryObservers.BACKEND) {inner++;{}}
        assertEquals(0,inner)
    }
}
