package net.eplayhd.app

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging

/**
 * Firebase is optional at runtime: the template google-services.json
 * ships with placeholder values so a first APK can be built before
 * Sharif creates his real Firebase project. If Firebase cannot start,
 * the app still works as a normal app — push simply stays off until
 * the real google-services.json is dropped in and the app rebuilt.
 */
class EPlayHDApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            FirebaseApp.initializeApp(this)
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    DeviceRegistration.register(this, task.result)
                }
            }
            // Everyone gets general announcements; match alerts are
            // sent to individual tokens from the admin panel.
            FirebaseMessaging.getInstance().subscribeToTopic("all")
        } catch (e: Exception) {
            Log.w("EPlayHD", "Firebase unavailable (template config?), push disabled: ${e.message}")
        }
    }
}
