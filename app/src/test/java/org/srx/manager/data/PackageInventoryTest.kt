package org.srx.manager.data

import android.os.RemoteException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageInventoryTest {
  @Test
  fun parsesUserIdsAndSerialsFromBinderReply() {
    assertEquals(
        listOf(UserIdentity(0, 42), UserIdentity(10, 410)),
        parseUserIdentities(longArrayOf(0, 42, 10, 410)),
    )
  }

  @Test
  fun onlyUnbindsWhenTheBindingFailedOrBinderDied() {
    assertTrue(shouldUnbindInventoryService(IOException("bind failed"), false))
    assertFalse(shouldUnbindInventoryService(IOException("query failed"), true))
    assertTrue(shouldUnbindInventoryService(RemoteException("binder died"), true))
    assertEquals(
        false,
        shouldUnbindInventoryService(CancellationException("caller cancelled"), true),
    )
    assertEquals(
        false,
        shouldUnbindInventoryService(CancellationException("caller cancelled"), false),
    )
  }

  @Test
  fun rejectsIncompleteInvalidAndDuplicateUserIdentities() {
    for (values in
        listOf(
            longArrayOf(),
            longArrayOf(0),
            longArrayOf(-1, 1),
            longArrayOf(Int.MAX_VALUE.toLong() + 1, 1),
            longArrayOf(0, -1),
            longArrayOf(10, 10, 10, 11),
        )) {
      assertThrows(IOException::class.java) { parseUserIdentities(values) }
    }
  }
}
