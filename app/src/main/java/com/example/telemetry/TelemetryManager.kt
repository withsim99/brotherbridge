package com.example.telemetry

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object TelemetryManager {
    private const val PREFS_NAME = "app_telemetry_prefs"
    private const val KEY_FIRST_OPEN_LOGGED = "first_open_logged"
    private const val KEY_INSTALL_ID = "install_id"
    private const val COLLECTION_INSTALLS = "installs"
    private const val IPIFY_ENDPOINT = "https://api64.ipify.org?format=json"
    private const val IP_TIMEOUT_MS = 3_000
    private const val FIRESTORE_TIMEOUT_MS = 5_000
    private const val KNOWN_BAD_ANDROID_ID = "9774d56d682e549c"

    private val isLoggingInProgress = AtomicBoolean(false)

    suspend fun logFirstOpenIfNeeded(context: Context) = withContext(Dispatchers.IO) {
        val projectId = BuildConfig.FIREBASE_PROJECT_ID.trim()
        val apiKey = BuildConfig.FIREBASE_API_KEY.trim()
        if (projectId.isEmpty() || apiKey.isEmpty()) {
            return@withContext
        }

        val appContext = context.applicationContext ?: context
        val prefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            return@withContext
        }

        if (prefs.getBoolean(KEY_FIRST_OPEN_LOGGED, false)) {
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

            val deviceId = getUniqueDeviceId(appContext, installId)
            val manufacturer = (Build.MANUFACTURER ?: "unknown").take(64)
            val model = (Build.MODEL ?: "unknown").take(64)
            val deviceName = getDeviceName(appContext).take(100)
            val androidVersion = (Build.VERSION.RELEASE ?: "unknown").take(32)
            val appVersion = getAppVersionName(appContext).take(32)
            val ip = fetchPublicIp()

            val commitUrl = "https://firestore.googleapis.com/v1/projects/$projectId" +
                "/databases/(default)/documents:commit?key=${URLEncoder.encode(apiKey, "UTF-8")}"
            val docName = "projects/$projectId/databases/(default)/documents/$COLLECTION_INSTALLS/$deviceId"

            val installEntry = JSONObject().put(
                "mapValue",
                JSONObject().put(
                    "fields",
                    JSONObject()
                        .put("installId", stringVal(installId))
                        .put("manufacturer", stringVal(manufacturer))
                        .put("model", stringVal(model))
                        .put("deviceName", stringVal(deviceName))
                        .put("androidVersion", stringVal(androidVersion))
                        .put("appVersion", stringVal(appVersion))
                        .put("ip", stringVal(ip))
                        .put("openedAt", timestampVal(nowIsoUtc())),
                ),
            )

            // 1. Try creating a brand-new device document first
            val createWrite = JSONObject()
                .put("currentDocument", JSONObject().put("exists", false))
                .put(
                    "update",
                    JSONObject()
                        .put("name", docName)
                        .put(
                            "fields",
                            JSONObject()
                                .put("deviceId", stringVal(deviceId))
                                .put("installCount", intVal(1L))
                                .put(
                                    "installHistory",
                                    JSONObject().put(
                                        "arrayValue",
                                        JSONObject().put("values", JSONArray().put(installEntry)),
                                    ),
                                ),
                        ),
                )
                .put(
                    "updateTransforms",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("fieldPath", "firstOpenedAt")
                                .put("setToServerValue", "REQUEST_TIME"),
                        )
                        .put(
                            JSONObject()
                                .put("fieldPath", "lastOpenedAt")
                                .put("setToServerValue", "REQUEST_TIME"),
                        ),
                )

            val createStatus = postJson(commitUrl, JSONObject().put("writes", JSONArray().put(createWrite)))
            if (createStatus in 200..299) {
                markLogged(prefs)
                return@withContext
            }

            // 2. If document already exists, append the fresh reinstall snapshot to installHistory
            if (createStatus == 400 || createStatus == 403 || createStatus == 409) {
                val updateWrite = JSONObject()
                    .put("currentDocument", JSONObject().put("exists", true))
                    .put("update", JSONObject().put("name", docName))
                    .put("updateMask", JSONObject().put("fieldPaths", JSONArray()))
                    .put(
                        "updateTransforms",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("fieldPath", "installCount")
                                    .put("increment", intVal(1L)),
                            )
                            .put(
                                JSONObject()
                                    .put("fieldPath", "lastOpenedAt")
                                    .put("setToServerValue", "REQUEST_TIME"),
                            )
                            .put(
                                JSONObject()
                                    .put("fieldPath", "installHistory")
                                    .put(
                                        "appendMissingElements",
                                        JSONObject().put("values", JSONArray().put(installEntry)),
                                    ),
                            ),
                    )

                val updateStatus = postJson(commitUrl, JSONObject().put("writes", JSONArray().put(updateWrite)))
                // Mark logged on success, or on 403 (e.g., 50-entry cap hit) so it stops retrying forever
                if (updateStatus in 200..299 || updateStatus == 403) {
                    markLogged(prefs)
                }
            }
        } catch (_: Throwable) {
            // Offline or transient network error -> retry on next launch
        } finally {
            isLoggingInProgress.set(false)
        }
    }

    private fun markLogged(prefs: SharedPreferences) {
        try {
            prefs.edit().putBoolean(KEY_FIRST_OPEN_LOGGED, true).apply()
        } catch (_: Throwable) {
            // Ignore SharedPreferences commit failures
        }
    }

    private fun postJson(urlString: String, body: JSONObject): Int {
        var connection: HttpURLConnection? = null
        return try {
            val payloadBytes = body.toString().toByteArray(Charsets.UTF_8)
            connection = (URL(urlString).openConnection() as? HttpURLConnection)?.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = FIRESTORE_TIMEOUT_MS
                readTimeout = FIRESTORE_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setFixedLengthStreamingMode(payloadBytes.size)
            } ?: return -1

            connection.outputStream.use { it.write(payloadBytes) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            stream?.use { it.readBytes() }
            code
        } catch (_: Throwable) {
            -1
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
                // Ignore disconnect errors
            }
        }
    }

    private fun stringVal(value: String): JSONObject =
        JSONObject().put("stringValue", value)

    private fun intVal(value: Long): JSONObject =
        JSONObject().put("integerValue", value.toString())

    private fun timestampVal(isoUtc: String): JSONObject =
        JSONObject().put("timestampValue", isoUtc)

    private fun nowIsoUtc(): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        formatter.timeZone = TimeZone.getTimeZone("UTC")
        return formatter.format(Date())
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
                connectTimeout = IP_TIMEOUT_MS
                readTimeout = IP_TIMEOUT_MS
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
