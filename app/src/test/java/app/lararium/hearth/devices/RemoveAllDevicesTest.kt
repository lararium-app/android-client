package app.lararium.hearth.devices

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoveAllDevicesTest {

    /** Records every call, in order, and answers from a script. */
    private class FakeApi(
        private val list: DeviceListResult,
        private val forgets: Map<String, ForgetOutcome> = emptyMap(),
    ) : DevicesApi {
        val calls = mutableListOf<String>()

        override suspend fun list(): DeviceListResult {
            calls += "list"
            return list
        }

        override suspend fun forget(deviceId: String): ForgetOutcome {
            calls += "forget:$deviceId"
            return forgets[deviceId] ?: ForgetOutcome.REMOVED
        }
    }

    private fun devices(vararg ids: String) = DeviceListResult.Ok(ids.map { HearthDevice(it, it) })

    @Test
    fun forgetsEveryOtherDeviceFirst_andThisPhoneLast() = runTest {
        val api = FakeApi(devices("pixel-me", "tablet", "laptop"))

        val outcome = RemoveAllDevices.run(api, ownDeviceId = "pixel-me")

        assertEquals(RemoveAllDevices.Outcome.Done(3), outcome)
        assertEquals(listOf("list", "forget:laptop", "forget:tablet", "forget:pixel-me"), api.calls)
    }

    @Test
    fun thisPhoneIsNeverForgottenBeforeAnotherDevice() = runTest {
        // The phone's credential authorizes every call; revoking it early would strand the rest.
        val api = FakeApi(devices("a", "b", "me", "c", "d"))
        RemoveAllDevices.run(api, ownDeviceId = "me")
        assertEquals("forget:me", api.calls.last())
    }

    @Test
    fun anotherDeviceFailing_keepsThisPhonePaired_andReportsWhichOne() = runTest {
        val api = FakeApi(devices("me", "tablet", "laptop"), mapOf("tablet" to ForgetOutcome.FAILED))

        val outcome = RemoveAllDevices.run(api, ownDeviceId = "me")

        assertEquals(RemoveAllDevices.Outcome.Partial(removed = 1, failed = listOf("tablet")), outcome)
        assertFalse("this phone must not be forgotten while others remain", "forget:me" in api.calls)
    }

    @Test
    fun aRejectedCredentialOnAnotherDevice_isAFailure_notSuccess() = runTest {
        val api = FakeApi(devices("me", "tablet"), mapOf("tablet" to ForgetOutcome.UNAUTHORIZED))
        val outcome = RemoveAllDevices.run(api, ownDeviceId = "me")
        assertEquals(RemoveAllDevices.Outcome.Partial(0, listOf("tablet")), outcome)
        assertFalse("forget:me" in api.calls)
    }

    @Test
    fun alreadyGoneDevicesCountAsRemoved() = runTest {
        val api = FakeApi(devices("me", "tablet"), mapOf("tablet" to ForgetOutcome.ALREADY_GONE))
        assertEquals(RemoveAllDevices.Outcome.Done(2), RemoveAllDevices.run(api, "me"))
    }

    @Test
    fun ownRemovalFailing_leavesThePhonePaired() = runTest {
        val api = FakeApi(devices("me", "tablet"), mapOf("me" to ForgetOutcome.FAILED))
        val outcome = RemoveAllDevices.run(api, ownDeviceId = "me")
        assertEquals(RemoveAllDevices.Outcome.Partial(removed = 1, failed = listOf("me")), outcome)
    }

    @Test
    fun ownCredentialAlreadyRevokedByItsOwnRemoval_isSuccess() = runTest {
        // The hearth revokes the phone's token as it forgets the phone, so a 401 here is the end state.
        val api = FakeApi(devices("me"), mapOf("me" to ForgetOutcome.UNAUTHORIZED))
        assertEquals(RemoveAllDevices.Outcome.Done(1), RemoveAllDevices.run(api, "me"))
    }

    @Test
    fun listFailure_removesNothing() = runTest {
        val api = FakeApi(DeviceListResult.Failed(503))
        assertEquals(RemoveAllDevices.Outcome.ListFailed(503), RemoveAllDevices.run(api, "me"))
        assertEquals(listOf("list"), api.calls)
    }

    @Test
    fun unboundCredential_removesOthersOnly_andStillCompletes() = runTest {
        val api = FakeApi(devices("tablet", "laptop"))
        val outcome = RemoveAllDevices.run(api, ownDeviceId = null)
        assertEquals(RemoveAllDevices.Outcome.Done(2), outcome)
        assertEquals(listOf("list", "forget:laptop", "forget:tablet"), api.calls)
    }

    @Test
    fun thisPhoneNotInTheList_isNotForgottenAgain() = runTest {
        val api = FakeApi(devices("tablet"))
        assertEquals(RemoveAllDevices.Outcome.Done(1), RemoveAllDevices.run(api, ownDeviceId = "me"))
        assertEquals(listOf("list", "forget:tablet"), api.calls)
    }

    @Test
    fun nothingPaired_isDoneWithZero() = runTest {
        val api = FakeApi(devices())
        assertEquals(RemoveAllDevices.Outcome.Done(0), RemoveAllDevices.run(api, "me"))
        assertEquals(listOf("list"), api.calls)
    }

    @Test
    fun copy_describesEachOutcomeAndWarnsAboutThisPhone() {
        assertTrue(RemoveAllDevices.Copy.DIALOG_BODY.contains("including this one"))
        assertTrue(RemoveAllDevices.Copy.DIALOG_BODY.contains("paired again"))
        assertEquals("Removed 1 device. This phone is unpaired.", RemoveAllDevices.Copy.message(RemoveAllDevices.Outcome.Done(1)))
        assertEquals("Removed 3 devices. This phone is unpaired.", RemoveAllDevices.Copy.message(RemoveAllDevices.Outcome.Done(3)))
        val partial = RemoveAllDevices.Copy.message(RemoveAllDevices.Outcome.Partial(1, listOf("a", "b")))
        assertTrue(partial.contains("2 device(s)") && partial.contains("still paired"))
        assertTrue(RemoveAllDevices.Copy.message(RemoveAllDevices.Outcome.ListFailed(0)).contains("nothing was removed"))
    }
}
