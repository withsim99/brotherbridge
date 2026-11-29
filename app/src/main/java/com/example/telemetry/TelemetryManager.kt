package com.example.telemetry

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object TelemetryManager {
    private const val PREFS_NAME = "app_telemetry_prefs"
    private const val KEY_FIRST_OPEN_LOGGED = "first_open_logged"
    private const val KEY_INSTALL_ID = "install_id"
    private const val COLLECTION_INSTALLS = "installs"
    private const val IPIFY_ENDPOINT = "https://api64.ipify.org?format=json"
    private const val NETWORK_TIMEOUT_MS = 3_000

    private val isLoggingInProgress = AtomicBoolean(false)

    suspend fun logFirstOpenIfNeeded(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            return@withContext
        }

        if (prefs.getBoolean(KEY_FIRST_OPEN_LOGGED, false)) {
            return@withContext
        }

        val firebaseReady = try {
            FirebaseApp.getApps(appContext).isNotEmpty()
        } catch (_: Throwable) {
            false
        }
        if (!firebaseReady) {
            return@withContext
        }

        if (!isLoggingInProgress.compareAndSet(false, true)) {
            return@withContext
        }

        try {
            val installId = prefs.getString(KEY_INSTALL_ID, null)
                ?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also { generatedId ->
                    prefs.edit().putString(KEY_INSTALL_ID, generatedId).apply()
                }

            try {
                FirebaseAnalytics.getInstance(appContext)
                    .setUserProperty("install_id", installId)
            } catch (_: Throwable) {
                // Never block or crash on analytics errors
            }

            val manufacturer = (Build.MANUFACTURER ?: "unknown").take(64)
            val model = (Build.MODEL ?: "unknown").take(64)
            val deviceName = getDeviceName(appContext).take(100)
            val androidVersion = (Build.VERSION.RELEASE ?: "unknown").take(32)
            val appVersion = getAppVersionName(appContext).take(32)
            val ip = fetchPublicIp()

            val payload = hashMapOf<String, Any>(
                "installId" to installId,
                "manufacturer" to manufacturer,
                "model" to model,
                "deviceName" to deviceName,
                "androidVersion" to androidVersion,
                "appVersion" to appVersion,
                "ip" to ip,
                "firstOpenedAt" to FieldValue.serverTimestamp(),
            )

            try {
                FirebaseFirestore.getInstance()
                    .collection(COLLECTION_INSTALLS)
                    .document(installId)
                    .set(payload)
                    .addOnSuccessListener {
                        try {
                            prefs.edit().putBoolean(KEY_FIRST_OPEN_LOGGED, true).apply()
                        } catch (_: Throwable) {
                            // Ignore SharedPreferences commit failures
                        } finally {
                            isLoggingInProgress.set(false)
                        }
                    }
                    .addOnFailureListener {
                        isLoggingInProgress.set(false)
                    }
            } catch (_: Throwable) {
                isLoggingInProgress.set(false)
            }
        } catch (_: Throwable) {
            isLoggingInProgress.set(false)
        }
    }

    private fun getDeviceName(context: Context): String {
        return try {
            val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                Settings.Global.DEVICE_NAME
            } else {
                "device_name"
            }
            Settings.Global.getString(context.contentResolver, key)
                ?.takeIf { it.isNotBlank() }
                ?: Build.MODEL
                ?: "unknown"
        } catch (_: Throwable) {
            Build.MODEL ?: "unknown"
        }
    }

    private fun getAppVersionName(context: Context): String {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            packageInfo.versionName?.takeIf { it.isNotBlank() } ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun fetchPublicIp(): String {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(IPIFY_ENDPOINT)
            connection = (url.openConnection() as? HttpURLConnection)?.apply {
                requestMethod = "GET"
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                useCaches = false
            } ?: return "unknown"

            if (connection.responseCode in 200..299) {
                val responseBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
                JSONObject(responseBody).optString("ip").takeIf { it.isNotBlank() } ?: "unknown"
            } else {
                "unknown"
            }
        } catch (_: Throwable) {
            "unknown"
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
                // Ignore disconnect errors
            }
        }
    }
}
