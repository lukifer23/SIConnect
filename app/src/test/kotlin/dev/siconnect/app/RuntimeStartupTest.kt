package dev.siconnect.app

import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RuntimeStartupTest {
    @Test fun deferredFilesystemFailureDoesNotBlockOtherStagesAndRetryNeverRepeatsAuthorityRecovery()=runBlocking {
        val dir=Files.createTempDirectory("siconnect-startup-")
        try {
            val essential=dir.resolve("authority.txt");val missing=dir.resolve("missing/output.txt");val later=dir.resolve("later.txt")
            val startup=RuntimeStartup(listOf(
                StartupStep("authority","Authority recovery",true) {Files.writeString(essential,"exactly once")},
                StartupStep("maintenance","Saved maintenance",false) {Files.writeString(missing,"completed")},
                StartupStep("later","Unrelated stage",false) {Files.writeString(later,"ready")},
            ))
            startup.start();startup.restore()
            assertEquals(listOf("READY","FAILED","READY"),startup.stages.value.map {it.state})
            assertEquals("ready",Files.readString(later));assertFalse(Files.exists(missing))
            Files.createDirectories(missing.parent)
            val retries=coroutineScope {listOf(async {startup.retryDeferred()},async {startup.retryDeferred()}).awaitAll()}
            assertEquals(1,retries.flatten().size)
            assertEquals("completed",Files.readString(missing));assertEquals("exactly once",Files.readString(essential))
            assertEquals(listOf(1,2,1),startup.stages.value.map {it.attempts})
            assertTrue(startup.stages.value.all {it.state=="READY" && it.errorType==null})
        } finally {dir.toFile().deleteRecursively()}
    }

    @Test fun essentialFilesystemFailurePreservesDataAndRefusesInProcessReplay()=runBlocking {
        val dir=Files.createTempDirectory("siconnect-critical-startup-")
        try {
            val saved=dir.resolve("saved.txt");Files.writeString(saved,"owner data")
            val forbidden=dir.resolve("must-not-run.txt")
            val startup=RuntimeStartup(listOf(
                StartupStep("database","Database",true) {Files.newOutputStream(dir).use {it.write(1)}},
                StartupStep("later","Deferred task",false) {Files.writeString(forbidden,"wrong")},
            ))
            try {startup.start();fail("Essential failure was swallowed")} catch(_:java.io.IOException) { }
            assertEquals(listOf("FAILED","PENDING"),startup.stages.value.map {it.state})
            try {startup.retryDeferred();fail("Essential recovery was replayed")} catch(_:IllegalStateException) { }
            try {startup.start();fail("Startup ran twice")} catch(_:IllegalStateException) { }
            assertEquals(1,startup.stages.value.first().attempts)
            assertEquals("owner data",Files.readString(saved));assertFalse(Files.exists(forbidden))
        } finally {dir.toFile().deleteRecursively()}
    }

    @Test fun cancelledDeferredTaskRemainsExplicitAndOnlyRetriesWhenRequested()=runBlocking {
        val dir=Files.createTempDirectory("siconnect-interrupted-startup-")
        try {
            val entered=CompletableDeferred<Unit>();var complete=false
            val startup=RuntimeStartup(listOf(
                StartupStep("authority","Authority recovery",true) {Files.writeString(dir.resolve("authority"),"preserved")},
                StartupStep("deferred","Deferred stage",false) {if(!complete) {entered.complete(Unit);awaitCancellation()} else Files.writeString(dir.resolve("result"),"done")},
            ))
            val job=launch {startup.start();startup.restore()};entered.await();job.cancelAndJoin()
            assertEquals("INTERRUPTED",startup.stages.value.last().state);assertFalse(Files.exists(dir.resolve("result")))
            complete=true;assertEquals(listOf("deferred"),startup.retryDeferred())
            assertEquals(1,startup.stages.value.first().attempts);assertEquals("done",Files.readString(dir.resolve("result")))
        } finally {dir.toFile().deleteRecursively()}
    }

    @Test fun restorationWaitsForAdmissionRunsOnceAndFailureStaysRetryable()=runBlocking {
        val order=mutableListOf<String>();val reported=mutableListOf<String>();var failRestore=true
        val startup=RuntimeStartup(listOf(
            StartupStep("authority","Authority recovery",true) {order+="authority"},
            StartupStep("backend","Observe backend",false,admission=true) {order+="backend"},
            StartupStep("schedules","Restore schedules",false) {order+="schedules";if(failRestore) error("transient")},
            StartupStep("reminders","Restore reminders",false) {order+="reminders"},
        )) {stage -> reported+="${stage.id}:${stage.state}"}
        try {startup.restore();fail("Restoration ran before admission")} catch(_:IllegalStateException) { }
        startup.start()
        assertEquals("Admission does not wait for restoration",listOf("authority","backend"),order)
        assertEquals(listOf("READY","READY","PENDING","PENDING"),startup.stages.value.map {it.state})
        assertTrue(startup.restore());assertFalse("Restoration is not repeated",startup.restore())
        assertEquals(listOf("authority","backend","schedules","reminders"),order)
        assertEquals(listOf("authority:READY","backend:READY","schedules:FAILED","reminders:READY"),reported)
        failRestore=false
        assertEquals(listOf("schedules"),startup.retryDeferred())
        assertTrue(startup.stages.value.all {it.state=="READY"})
        try {StartupStep("bad","Required later",true,admission=false) {};fail("Required work must gate admission")} catch(_:IllegalArgumentException) { }
    }
}
