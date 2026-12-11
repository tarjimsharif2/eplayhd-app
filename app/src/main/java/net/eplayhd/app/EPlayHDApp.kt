package net.eplayhd.app

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging

/**
 * Firebase is optional at runtime: if Firebase cannot start, the app
 * still works as a normal app — push simply stays off. The real
 * google-services.json (Sharif's Firebase project) is in
 * app/google-services.json; if it is ever replaced, rebuild.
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
        } catch (_: Exception) {
            // Never log the exception detail.
            Log.w("EPlayHD", "Firebase unavailable, push disabled")
        }
    }
}
