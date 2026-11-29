package org.srx.manager.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AppConfigWritesTest {
  @Test
  fun coalescesWritesPerPackage() = runBlocking {
    val writes = AppConfigWrites(CoroutineScope(SupervisorJob() + Dispatchers.Default), 5)
    val saved = java.util.Collections.synchronizedList(mutableListOf<String>())
    writes.schedule("a") { saved += "a-old" }
    writes.schedule("b") { saved += "b" }
    writes.schedule("a") { saved += "a-new" }
    writes.await("a")
    writes.await("b")
    delay(20)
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
    val writes = AppConfigWrites(CoroutineScope(SupervisorJob() + Dispatchers.Default), 1)
    val entered = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val saved = mutableListOf<String>()
    writes.schedule("a") {
      entered.complete(Unit)
      finish.await()
      saved += "automatic"
    }
    entered.await()
    val explicit = async { writes.replace("a") { saved += "explicit" } }
    delay(10)
    assertEquals(emptyList<String>(), saved)
    finish.complete(Unit)
    explicit.await()
    writes.schedule("b") { saved += "stale" }
    writes.replace("b") { saved += "replacement" }
    writes.await("b")
    delay(10)
    assertEquals(listOf("automatic", "explicit", "replacement"), saved)
  }
}
