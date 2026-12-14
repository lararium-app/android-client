package app.lararium.hearth.devices

/**
 * "Remove all devices": forget every device paired with this hearth, this phone
 * last, so the credential that authorizes the calls stays valid until the end.
 *
 * The phone is only unpaired locally (see [Outcome.Done]) once the hearth has
 * confirmed everything is gone. Any failure leaves the phone paired and able to
 * retry; it never ends up locked out of a hearth that still lists it.
 */
object RemoveAllDevices {

    sealed class Outcome {
        /** Every device, this phone included, is gone. The caller should unpair locally. */
        data class Done(val removed: Int) : Outcome()

        /** Some devices could not be removed. Nothing was done to this phone's own pairing. */
        data class Partial(val removed: Int, val failed: List<String>) : Outcome()

        /** The device list could not be read, so nothing was removed. */
        data class ListFailed(val status: Int) : Outcome()
    }

    /**
     * @param ownDeviceId this phone's id on the hearth, or null for a credential that
     * is not bound to a device (then only the other devices are removed).
     */
    suspend fun run(api: DevicesApi, ownDeviceId: String?): Outcome {
        val devices = when (val listed = api.list()) {
            is DeviceListResult.Ok -> listed.devices
            is DeviceListResult.Failed -> return Outcome.ListFailed(listed.status)
        }

        val others = devices.map { it.id }.filter { it != ownDeviceId }.sorted()
        var removed = 0
        val failed = mutableListOf<String>()
        for (id in others) {
            when (api.forget(id)) {
                ForgetOutcome.REMOVED, ForgetOutcome.ALREADY_GONE -> removed++
                ForgetOutcome.UNAUTHORIZED, ForgetOutcome.FAILED -> failed += id
            }
        }
        if (failed.isNotEmpty()) return Outcome.Partial(removed, failed)

        if (ownDeviceId != null && devices.any { it.id == ownDeviceId }) {
            when (api.forget(ownDeviceId)) {
                ForgetOutcome.REMOVED, ForgetOutcome.ALREADY_GONE -> removed++
                // The hearth revokes this phone's credential as it removes the record, so a
                // rejected credential here means it is already gone: that is success.
                ForgetOutcome.UNAUTHORIZED -> removed++
                ForgetOutcome.FAILED -> return Outcome.Partial(removed, listOf(ownDeviceId))
            }
        }
        return Outcome.Done(removed)
    }

    /** User-facing copy, kept here so it is covered by unit tests. */
    object Copy {
        const val BUTTON = "Remove all devices"
        const val DIALOG_TITLE = "Remove all devices?"
        const val DIALOG_BODY =
            "This removes every device paired with this hearth, including this one, and " +
                "revokes their access. Each device must be paired again with a new code from " +
                "the hearth. This phone will be unpaired."
        const val CONFIRM = "Remove all"
        const val CANCEL = "Cancel"

        fun message(outcome: Outcome): String = when (outcome) {
            is Outcome.Done ->
                if (outcome.removed == 1) {
                    "Removed 1 device. This phone is unpaired."
                } else {
                    "Removed ${outcome.removed} devices. This phone is unpaired."
                }
            is Outcome.Partial ->
                "Could not remove ${outcome.failed.size} device(s); this phone is still paired. " +
                    "Check the connection and try again."
            is Outcome.ListFailed ->
                "Could not read the device list from the hearth; nothing was removed."
        }
    }
}
