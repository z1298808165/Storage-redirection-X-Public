package org.srx.manager.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class RootInventoryInstrumentedTest {
  @Test
  fun enumeratesAndResolvesOnlyTheRequestedUser() = runBlocking {
    val args = InstrumentationRegistry.getArguments()
    org.srx.manager.root.RootShell().use { root ->
      check(root.checkRoot()) { "管理应用 UID ${android.os.Process.myUid()} 未取得 root，未进入 Binder 清单查询" }
    }
    val user = args.getString("secondaryUser", "10").toInt()
    val secondaryOnly = args.getString("secondaryOnly", "me.fakerqu.test.storageredirect")
    val ownerOnly = args.getString("ownerOnly", "me.fakerqu.mediafileapi.test")
    val client = RootInventoryClient(ApplicationProvider.getApplicationContext<Context>())
    try {
      val users = client.listUsers()
      val target = users.firstOrNull { it.id == user } ?: error("user missing")
      val owner = users.first { it.id == 0 }
      assertTrue(target.serial >= 0)
      assertTrue(owner.serial >= 0)
      assertNotEquals(target, owner)
      val candidates = setOf(secondaryOnly, ownerOnly, "org.srx.absent")
      val secondary = client.query(target, candidates, true).packages
      assertTrue("secondary fixture missing", secondaryOnly in secondary)
      assertFalse(ownerOnly in secondary)
      assertTrue(secondary.values.all { it.info.uid / 100000 == user })
      assertEquals(setOf(secondaryOnly), client.query(target, candidates, false).packages.keys)
      assertEquals(setOf(ownerOnly), client.query(owner, candidates, false).packages.keys)
      assertThrows(IOException::class.java) {
        runBlocking { client.query(UserIdentity(target.id, target.serial + 1), candidates, true) }
      }
      assertThrows(IOException::class.java) {
        runBlocking { client.query(UserIdentity(20000, 20000), candidates, true) }
      }
      assertEquals(setOf(secondaryOnly), client.query(target, candidates, false).packages.keys)
    } finally {
      withContext(Dispatchers.Main.immediate) { client.close() }
    }
    Unit
  }

  @Test
  fun writerRejectionClosesPipe() = runBlocking {
    val pipe = ParcelFileDescriptor.createReliablePipe()
    submitInventoryWrite(
        Executor { throw RejectedExecutionException("writer stopped") },
        pipe[1],
    ) {
      error("rejected task must not execute")
    }
    assertFalse(pipe[1].fileDescriptor.valid())
    assertThrows(IOException::class.java) {
      runBlocking { readInventory(pipe[0], UserIdentity(10, 410), timeoutMs = 1_000) }
    }
    assertFalse(pipe[0].fileDescriptor.valid())
  }

  @Test
  fun readTimeoutClosesTheClientEndAndUnblocksTheWriter() = runBlocking {
    val pipe = ParcelFileDescriptor.createReliablePipe()
    val reader = pipe[0]
    val writer = pipe[1]
    try {
      val startedAt = android.os.SystemClock.elapsedRealtime()
      assertThrows(IOException::class.java) {
        runBlocking { readInventory(reader, UserIdentity(10, 410), timeoutMs = 100) }
      }
      assertTrue(android.os.SystemClock.elapsedRealtime() - startedAt < 2_000)
      assertFalse(reader.fileDescriptor.valid())
      assertThrows(IOException::class.java) {
        FileOutputStream(writer.fileDescriptor).use { it.write(ByteArray(64 * 1024)) }
      }
    } finally {
      writer.close()
    }
    Unit
  }

  @Test
  fun cancellationUnblocksPipeWriter() = runBlocking {
    val pipe = ParcelFileDescriptor.createReliablePipe()
    val reader = pipe[0]
    val writer = pipe[1]
    try {
      val read = async { readInventory(reader, UserIdentity(10, 410)) }
      kotlinx.coroutines.delay(100)
      read.cancelAndJoin()
      assertFalse(reader.fileDescriptor.valid())
      assertThrows(IOException::class.java) {
        FileOutputStream(writer.fileDescriptor).use { it.write(ByteArray(64 * 1024)) }
      }
    } finally {
      writer.close()
    }
    Unit
  }

  @Test
  fun abandonedReadKeepsWriterUsable() {
    val executor = Executors.newSingleThreadExecutor()
    val pipe = ParcelFileDescriptor.createReliablePipe()
    val started = CountDownLatch(1)
    val continueWrite = CountDownLatch(1)
    val finished = CountDownLatch(1)
    try {
      submitInventoryWrite(executor, pipe[1]) { writePipe ->
        started.countDown()
        check(continueWrite.await(2, TimeUnit.SECONDS))
        try {
          FileOutputStream(writePipe.fileDescriptor).use { it.write(ByteArray(64 * 1024)) }
        } finally {
          finished.countDown()
        }
      }
      assertTrue(started.await(2, TimeUnit.SECONDS))
      pipe[0].close()
      continueWrite.countDown()
      assertTrue(finished.await(2, TimeUnit.SECONDS))
      assertTrue(executor.submit<Boolean> { true }.get(2, TimeUnit.SECONDS))
      assertFalse(pipe[1].fileDescriptor.valid())
    } finally {
      continueWrite.countDown()
      runCatching { pipe[0].close() }
      runCatching { pipe[1].close() }
      executor.shutdownNow()
    }
  }

  @Test
  fun parcelRoundTripValidatesInventoryFrame() {
    val name = "org.srx.fixture"
    val app =
        ApplicationInfo().apply {
          packageName = name
          uid = 1012345
          icon = -1878130688
          sourceDir = "/base.apk"
          splitSourceDirs = arrayOf("/icons.apk")
        }
    val identity = UserIdentity(10, 1010)
    fun encode(rows: Map<String, PackageEntry>, user: UserIdentity = identity) =
        ByteArrayOutputStream()
            .also { InventoryWire.write(DataOutputStream(it), user, rows) }
            .toByteArray()
    val bytes = encode(mapOf(name to PackageEntry("应用", false, app)))
    fun read(raw: ByteArray, user: UserIdentity = identity) =
        InventoryWire.read(DataInputStream(raw.inputStream()), user)
    val row = read(bytes).packages.getValue(name)
    assertEquals(app.icon, row.info.icon)
    assertArrayEquals(app.splitSourceDirs, row.info.splitSourceDirs)
    assertEquals("应用", row.label)
    for (cut in listOf(0, 4, 8, bytes.size / 2, bytes.size - 1)) assertThrows(
        IOException::class.java
    ) {
      read(bytes.copyOf(cut))
    }
    assertThrows(IOException::class.java) { read(bytes + 0.toByte()) }
    assertThrows(IOException::class.java) { read(bytes, UserIdentity(0, 0)) }
    assertThrows(IOException::class.java) {
      read(bytes, identity.copy(serial = identity.serial + 1))
    }
    val invalidUid =
        ApplicationInfo().apply {
          packageName = name
          uid = 10123
        }
    assertThrows(IOException::class.java) {
      read(encode(mapOf(name to PackageEntry("应用", false, invalidUid))))
    }
    val differentPackage =
        ApplicationInfo().apply {
          packageName = "org.srx.other"
          uid = app.uid
        }
    assertThrows(IOException::class.java) {
      read(encode(mapOf(name to PackageEntry("应用", false, differentPackage))))
    }
    assertThrows(IOException::class.java) {
      read(encode(mapOf("bad/name" to PackageEntry("应用", false, app))))
    }
    val invalidParcel =
        ByteArrayOutputStream().also { out ->
          DataOutputStream(out).use { d ->
            d.writeInt(identity.id)
            d.writeLong(identity.serial)
            d.writeInt(1)
            d.writeUTF(name)
            d.writeUTF("应用")
            d.writeBoolean(false)
            d.writeInt(1)
            d.writeByte(0)
          }
        }
    assertThrows(IOException::class.java) { read(invalidParcel.toByteArray()) }
    val excessiveCount =
        ByteArrayOutputStream().also { out ->
          DataOutputStream(out).use { d ->
            d.writeInt(identity.id)
            d.writeLong(identity.serial)
            d.writeInt(100001)
          }
        }
    assertThrows(IOException::class.java) { read(excessiveCount.toByteArray()) }
    val empty =
        ByteArrayOutputStream()
            .also { InventoryWire.write(DataOutputStream(it), identity, emptyMap()) }
            .toByteArray()
    assertTrue(read(empty).packages.isEmpty())
    val duplicate =
        ByteArrayOutputStream().also { out ->
          DataOutputStream(out).use { d ->
            d.writeInt(10)
            d.writeLong(identity.serial)
            d.writeInt(2)
            repeat(2) { d.write(bytes, 16, bytes.size - 20) }
            d.write(bytes, bytes.size - 4, 4)
          }
        }
    assertThrows(IOException::class.java) { read(duplicate.toByteArray()) }
  }
}
