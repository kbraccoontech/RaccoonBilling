package io.github.kbraccoontech.raccoonbilling.platform

import android.app.Activity
import android.app.Application
import android.os.Bundle
import io.github.kbraccoontech.raccoonbilling.gateway.ActivitySource
import java.lang.ref.WeakReference

/**
 * The Activity that is resumed right now, held weakly. `launchBillingFlow` needs one, but a ViewModel must not
 * hold an Activity. No Activity resumed = the purchase answers `Failed(NoActivity)`.
 */
internal class ForegroundActivityTracker : Application.ActivityLifecycleCallbacks, ActivitySource {
    @Volatile private var resumed: WeakReference<Activity>? = null

    override fun resumed(): Activity? = resumed?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    override fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
