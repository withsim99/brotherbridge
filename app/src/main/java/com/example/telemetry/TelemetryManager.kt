package com.example.telemetry

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object TelemetryManager {
    private const val PREFS_NAME = "app_telemetry_prefs"
    private const val KEY_FIRST_OPEN_LOGGED = "first_open_logged"
    private const val KEY_INSTALL_ID = "install_id"
    private const val COLLECTION_INSTALLS = "installs"
    private const val IPIFY_ENDPOINT = "https://api64.ipify.org?format=json"
    private const val NETWORK_TIMEOUT_MS = 3_000
    private const val KNOWN_BAD_ANDROID_ID = "9774d56d682e549c"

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
            // Unique per install (resets on reinstall/clear data)
            val installId = prefs.getString(KEY_INSTALL_ID, null)
                ?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also { generatedId ->
                    prefs.edit().putString(KEY_INSTALL_ID, generatedId).apply()
                }

            // Unique per physical device (survives reinstall for same signing key)
            val deviceId = getUniqueDeviceId(appContext, installId)

            try {
                val analytics = FirebaseAnalytics.getInstance(appContext)
                analytics.setUserProperty("install_id", installId)
                // GA4 user property values max out at 36 characters
                analytics.setUserProperty("device_id", deviceId.take(36))
            } catch (_: Throwable) {
                // Never block or crash on analytics errors
            }

            val manufacturer = (Build.MANUFACTURER ?: "unknown").take(64)
            val model = (Build.MODEL ?: "unknown").take(64)
            val deviceName = getDeviceName(appContext).take(100)
            val androidVersion = (Build.VERSION.RELEASE ?: "unknown").take(32)
            val appVersion = getAppVersionName(appContext).take(32)
            val ip = fetchPublicIp()

            // Note: Firestore prohibits FieldValue.serverTimestamp() inside arrays,
            // so each array entry uses Timestamp.now(), while top-level firstOpenedAt
            // and lastOpenedAt use authoritative FieldValue.serverTimestamp().
            val installEntry = hashMapOf<String, Any>(
                "installId" to installId,
                "manufacturer" to manufacturer,
                "model" to model,
                "deviceName" to deviceName,
                "androidVersion" to androidVersion,
                "appVersion" to appVersion,
                "ip" to ip,
                "openedAt" to Timestamp.now(),
            )

            val createPayload = hashMapOf<String, Any>(
                "deviceId" to deviceId,
                "installCount" to 1L,
                "firstOpenedAt" to FieldValue.serverTimestamp(),
                "lastOpenedAt" to FieldValue.serverTimestamp(),
                "installHistory" to listOf(installEntry),
            )

            val updatePayload = hashMapOf<String, Any>(
                "installCount" to FieldValue.increment(1L),
                "lastOpenedAt" to FieldValue.serverTimestamp(),
                "installHistory" to FieldValue.arrayUnion(installEntry),
            )

            val docRef = FirebaseFirestore.getInstance()
                .collection(COLLECTION_INSTALLS)
                .document(deviceId)

            // 1. Try creating a brand-new device document first
            docRef.set(createPayload)
                .addOnSuccessListener {
                    markLogged(prefs)
                }
                .addOnFailureListener { createError ->
                    val alreadyExists = createError is FirebaseFirestoreException &&
                        createError.code == FirebaseFirestoreException.Code.PERMISSION_DENIED

                    if (alreadyExists) {
                        // 2. Device already exists -> append fresh reinstall entry to installHistory
                        docRef.update(updatePayload)
                            .addOnSuccessListener {
                                markLogged(prefs)
                            }
                            .addOnFailureListener { updateError ->
                                // If history cap (50 entries) or rule rejects update, stop retrying forever
                                if (updateError is FirebaseFirestoreException &&
                                    updateError.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
                                ) {
                                    markLogged(prefs)
                                } else {
                                    isLoggingInProgress.set(false)
                                }
                            }
                    } else {
                        // Offline or transient network error -> retry on next launch
                        isLoggingInProgress.set(false)
                    }
                }
        } catch (_: Throwable) {
            isLoggingInProgress.set(false)
        }
    }

    private fun markLogged(prefs: SharedPreferences) {
        try {
            prefs.edit().putBoolean(KEY_FIRST_OPEN_LOGGED, true).apply()
        } catch (_: Throwable) {
            // Ignore SharedPreferences commit failures
        } finally {
            isLoggingInProgress.set(false)
        }
    }

    @SuppressLint("HardwareIds")
    private fun getUniqueDeviceId(context: Context, fallbackInstallId: String): String {
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                ?.takeIf { it.isNotBlank() && it != KNOWN_BAD_ANDROID_ID }
        } catch (_: Throwable) {
            null
        } ?: return fallbackInstallId

        return try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(androidId.toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(Locale.US, it) }
        } catch (_: Throwable) {
            fallbackInstallId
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
