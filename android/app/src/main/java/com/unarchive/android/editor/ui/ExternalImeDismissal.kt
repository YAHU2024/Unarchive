package com.unarchive.android.editor.ui

/** A settled hide in an uninterrupted body input session, not a vendor-specific hide reason. */
internal class ExternalImeDismissal(private var appHideRequest: Long) {
    data class Sample(
        val canTrack: Boolean,
        val targetVisible: Boolean,
        val insetRemaining: Boolean,
        val appHideRequest: Long,
    )

    private var sawKeyboard = false
    private var appHiding = false
    private var sawAppHideTarget = false

    fun disarm() { sawKeyboard = false }

    fun takeBackFromDock(cancelledHideRequest: Long) {
        // The body (or restoration) now owns the keyboard, not the previous panel request.
        appHideRequest = cancelledHideRequest
        appHiding = false
        sawAppHideTarget = false
        disarm()
    }

    fun observe(sample: Sample): Boolean {
        val present = sample.targetVisible || sample.insetRemaining
        if (sample.appHideRequest != appHideRequest) {
            appHideRequest = sample.appHideRequest
            appHiding = present
            sawAppHideTarget = false
            disarm()
        }
        if (!sample.canTrack) disarm()
        if (!present) {
            val externallyDismissed = sawKeyboard && !appHiding
            disarm()
            appHiding = false
            return externallyDismissed
        }
        if (appHiding) {
            if (!sample.targetVisible) sawAppHideTarget = true
            // A show that reverses an app hide must not suppress the user's next dismissal.
            else if (sawAppHideTarget) appHiding = false
        }
        if (sample.canTrack && sample.targetVisible && !appHiding) sawKeyboard = true
        return false
    }
}
