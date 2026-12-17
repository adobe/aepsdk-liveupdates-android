/*
  Copyright 2026 Adobe. All rights reserved.
  This file is licensed to you under the Apache License, Version 2.0 (the "License");
  you may not use this file except in compliance with the License. You may obtain a copy
  of the License at http://www.apache.org/licenses/LICENSE-2.0
  Unless required by applicable law or agreed to in writing, software distributed under
  the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR REPRESENTATIONS
  OF ANY KIND, either express or implied. See the License for the specific language
  governing permissions and limitations under the License.
*/

package com.adobe.marketing.mobile.liveupdatessample

import android.app.Application
import android.content.Context
import android.content.Intent
import android.util.Log
import com.adobe.marketing.mobile.Assurance
import com.adobe.marketing.mobile.Edge
import com.adobe.marketing.mobile.EventSource
import com.adobe.marketing.mobile.EventType
import com.adobe.marketing.mobile.Lifecycle
import com.adobe.marketing.mobile.LoggingMode
import com.adobe.marketing.mobile.Messaging
import com.adobe.marketing.mobile.MobileCore
import com.adobe.marketing.mobile.edge.identity.Identity
import com.adobe.marketing.mobile.messaging.liveupdate.ILiveUpdateListener
import com.adobe.marketing.mobile.messaging.liveupdate.LiveUpdatePlugin
import com.adobe.marketing.mobile.messaging.liveupdate.LiveUpdatePayload
import com.adobe.marketing.mobile.messaging.liveupdate.LiveUpdates
import com.google.firebase.messaging.FirebaseMessaging

class LiveUpdatesApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        MobileCore.setApplication(this)
        MobileCore.setLogLevel(LoggingMode.VERBOSE)
        // The platform requires every notification to declare a small icon. Replace this
        // placeholder drawable with the app's own resource (for example R.drawable.ic_notification).
        MobileCore.setSmallIconResourceID(android.R.drawable.ic_popup_reminder)

        // Extensions are registered only once a launch ID exists (see registerAndConfigure), so
        // no event is queued against an empty configuration on a fresh install.
        getSavedLaunchId(this)?.let { registerAndConfigure(it, getSavedStaging(this)) }
        MobileCore.addPlugins(LiveUpdatePlugin(SampleLiveUpdateStyleProvider(applicationContext)))
        val dismissedStore = DismissedLiveUpdateStore(applicationContext)
        LiveUpdates.setLiveUpdateInterceptor(
            SampleLiveUpdateInterceptor(applicationContext, dismissedStore)
        )

        // Optional: react to Live Update lifecycle events from the app side. The generic
        // onLiveUpdateReceived fires for every push; onStart / onUpdate / onEnd fire next
        // based on the envelope's event_type.
        LiveUpdates.setLiveUpdateListener(object : ILiveUpdateListener {
            override fun onLiveUpdateReceived(payload: LiveUpdatePayload) {
                Log.d(
                    TAG,
                    "Live Update received: id=${payload.notificationId} event=${payload.eventType}"
                )
            }

            override fun onStart(payload: LiveUpdatePayload) {
                Log.d(TAG, "Live Update START: id=${payload.notificationId} title='${payload.title}'")
                // On start, subscribe this device to the Live Update's topic so future
                // broadcast pushes for the same activity reach us. Topic subscribe /
                // unsubscribe is an application-side responsibility; the SDK exposes
                // tracking dispatch (trackTopicSubscribed) so the subscribe event lands in
                // AJO reporting alongside the lifecycle events. Fired only on Firebase
                // success so reporting counts reflect real server-side subscription state.
                val topic = payload.topicName ?: return
                FirebaseMessaging.getInstance().subscribeToTopic(topic)
                    .addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            // Pass the full payload so the subscribe event correlates to the
                            // originating campaign / journey via the push's _xdm.
                            LiveUpdates.trackTopicSubscribed(payload)
                            Log.d(TAG, "Subscribed to topic '$topic' (triggered by Live Update start).")
                        } else {
                            Log.w(TAG, "subscribeToTopic($topic) failed: ${task.exception?.localizedMessage}")
                        }
                    }
            }

            override fun onUpdate(payload: LiveUpdatePayload) {
                Log.d(TAG, "Live Update UPDATE: id=${payload.notificationId} title='${payload.title}'")
            }

            override fun onEnd(payload: LiveUpdatePayload) {
                Log.d(TAG, "Live Update END: id=${payload.notificationId} (chip will dismiss soon)")
                // Mirror of onStart: unsubscribe from the topic when the Live Update ends
                // and dispatch the corresponding tracking event on success.
                unsubscribeFromTopic(payload)
            }

            override fun onDismissed(payload: LiveUpdatePayload) {
                Log.d(
                    TAG,
                    "Live Update DISMISSED: id=${payload.notificationId} title='${payload.title}' " +
                        "event=${payload.eventType}"
                )
                // Remember the dismissal so the interceptor keeps this activity's future pushes
                // off-screen. Gated by the same feature flag as the interceptor.
                if (SampleLiveUpdateInterceptor.DISCARD_DISMISSED_UPDATES) {
                    dismissedStore.markDismissed(payload.notificationId)
                }
                unsubscribeFromTopic(payload)
            }

            override fun onClick(payload: LiveUpdatePayload) {
                // Opening the app / choosing the destination on a chip tap is the APP's
                // responsibility - the SDK only fires applicationOpened tracking and this
                // callback, it does not open the app or resolve any deep link. Here the sample
                // simply brings its own MainActivity to the foreground. A real app can route to a
                // specific screen using fields from the payload (notificationId, topicName, or
                // custom keys in contentState).
                Log.d(TAG, "Live Update CLICK: id=${payload.notificationId}; opening the app")
                val intent = Intent(applicationContext, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
            }
        })
    }

    private fun unsubscribeFromTopic(payload: LiveUpdatePayload) {
        val topic = payload.topicName ?: return
        FirebaseMessaging.getInstance().unsubscribeFromTopic(topic)
            .addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    // Pass the full payload so the unsubscribe event correlates to the
                    // originating campaign / journey via the push's _xdm.
                    LiveUpdates.trackTopicUnsubscribed(payload)
                    Log.d(TAG, "Unsubscribed from topic '$topic' (triggered by Live Update end).")
                } else {
                    Log.w(TAG, "unsubscribeFromTopic($topic) failed: ${task.exception?.localizedMessage}")
                }
            }
    }
    companion object {
        private const val TAG = "LiveUpdateSample"
        private const val PREFS = "live_updates_sample"
        private const val KEY_LAUNCH_ID = "launch_id"
        private const val KEY_STAGING = "staging"

        // Fill in with your own Assurance session URL (from Assurance > Create Session) to
        // debug this sample app with Assurance.
        private const val ASSURANCE_SESSION_URL = ""

        @Volatile
        private var extensionsRegistered = false

        // Messaging judges each event against the configuration as of dispatch. On a fresh
        // install the SDK's own startup events are dispatched while the configuration is still
        // empty, which blocks Messaging's queue for good. So on a fresh install Messaging is
        // registered only after the first configuration has loaded, and the push token and
        // lifecycle are held until then.
        private var configurationLoaded = false
        private var messagingDeferred = false
        private var pushReady = false
        private var pendingPushToken: String? = null

        @Synchronized
        fun syncPushToken(token: String) {
            if (pushReady) MobileCore.setPushIdentifier(token)
            else pendingPushToken = token
        }

        @Synchronized
        private fun onConfigurationLoaded() {
            if (configurationLoaded) return
            configurationLoaded = true
            if (messagingDeferred) {
                MobileCore.registerExtensions(listOf(Messaging.EXTENSION)) { finishStartup() }
            } else {
                finishStartup()
            }
        }

        @Synchronized
        private fun finishStartup() {
            MobileCore.lifecycleStart(null)
            pushReady = true
            pendingPushToken?.let { MobileCore.setPushIdentifier(it) }
            pendingPushToken = null
        }

        fun getSavedLaunchId(context: Context): String? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAUNCH_ID, null)?.takeIf { it.isNotBlank() }

        fun saveLaunchId(context: Context, launchId: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAUNCH_ID, launchId).apply()
        }

        fun getSavedStaging(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_STAGING, true)

        fun saveStaging(context: Context, staging: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_STAGING, staging).apply()
        }

        /**
         * Applies [launchId]. The first call also registers the extensions; later calls only
         * reconfigure. [deferMessaging] is for a fresh install with no saved configuration.
         */
        @Synchronized
        fun registerAndConfigure(launchId: String, staging: Boolean, deferMessaging: Boolean = false) {
            if (extensionsRegistered) {
                applyLaunchId(launchId, staging)
                return
            }
            extensionsRegistered = true
            messagingDeferred = deferMessaging
            val extensions = listOfNotNull(
                Messaging.EXTENSION.takeUnless { deferMessaging },
                Identity.EXTENSION,
                Lifecycle.EXTENSION,
                Edge.EXTENSION,
                Assurance.EXTENSION
            )
            MobileCore.registerExtensions(extensions) {
                MobileCore.registerEventListener(
                    EventType.CONFIGURATION,
                    EventSource.RESPONSE_CONTENT
                ) { event ->
                    if (!event.eventData.isNullOrEmpty()) onConfigurationLoaded()
                }
                applyLaunchId(launchId, staging)
                if (ASSURANCE_SESSION_URL.isNotEmpty()) Assurance.startSession(ASSURANCE_SESSION_URL)
            }
        }

        /**
         * Configures the SDK with the given launch (environment file) ID. [staging] routes Edge
         * to the int environment; when off, any previous programmatic override is cleared.
         */
        fun applyLaunchId(launchId: String, staging: Boolean) {
            if (!staging) MobileCore.clearUpdatedConfiguration()
            MobileCore.configureWithAppID(launchId)
            if (staging) {
                MobileCore.updateConfiguration(
                    hashMapOf("edge.environment" to "int") as Map<String, Any>
                )
            }
        }
    }
}
