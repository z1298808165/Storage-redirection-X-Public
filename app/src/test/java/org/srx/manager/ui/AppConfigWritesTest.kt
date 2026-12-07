package org.srx.manager.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AppConfigWritesTest {
  @Test
  fun replacementInvalidatesOnlyItsPendingProfiles() = runBlocking {
    val writes = AppConfigWrites(this, 20)
    val saved = mutableListOf<String>()
    writes.schedule("a:0") { saved += "old-owner" }
    writes.schedule("a:10") { saved += "old-secondary" }
    writes.schedule("b:0") { saved += "other-package" }
    writes.replacePackages(setOf("a")) { saved += "template" }
    writes.await("b:0")
    writes.schedule("b:10") { saved += "pre-restore" }
    writes.replacePackages(null) { saved += "restore" }
    writes.await("b:10")
    assertEquals(listOf("template", "other-package", "restore"), saved)
  }

  @Test
  fun coalescesWritesPerPackage() = runBlocking {
    val writes = AppConfigWrites(this, 5)
    val saved = mutableListOf<String>()
    writes.schedule("a") { saved += "a-old" }
    writes.schedule("b") { saved += "b" }
    writes.schedule("a") { saved += "a-new" }
    writes.await("a")
    writes.await("b")
    assertEquals(setOf("a-new", "b"), saved.toSet())
  }

  @Test
  fun newestAutomaticConfigFollowsAnAlreadyRunningWrite() = runBlocking {
    val writes = AppConfigWrites(CoroutineScope(SupervisorJob() + Dispatchers.Default), 1)
    val entered = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val saved = java.util.Collections.synchronizedList(mutableListOf<String>())
    writes.schedule("a") {
      entered.complete(Unit)
      finish.await()
      saved += "older"
    }
    entered.await()
    writes.schedule("a") { saved += "newest" }
    finish.complete(Unit)
    writes.await("a")
    assertEquals(listOf("older", "newest"), saved.toList())
  }

  @Test
  fun explicitSaveRespectsPendingWrites() = runBlocking {
    val writes = AppConfigWrites(this, 1)
    val entered = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val saved = mutableListOf<String>()
    writes.schedule("a") {
      entered.complete(Unit)
      finish.await()
      saved += "automatic"
    }
    entered.await()
    val explicit =
        async(start = CoroutineStart.UNDISPATCHED) { writes.replace("a") { saved += "explicit" } }
    assertEquals(emptyList<String>(), saved)
    finish.complete(Unit)
    explicit.await()
    writes.schedule("b") { saved += "stale" }
    writes.replace("b") { saved += "replacement" }
    writes.await("b")
    assertEquals(listOf("automatic", "explicit", "replacement"), saved)
  }
}
