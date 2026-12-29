package com.genshinhelper.odin.cloud

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

data class CloudPullResult(
    val ok: Boolean,
    val loggedIn: Boolean,
    val markedPinIds: Set<String> = emptySet(),
    val message: String = "",
)

data class CloudPushResult(
    val ok: Boolean,
    val loggedIn: Boolean,
    val message: String = "",
)

/**
 * Direct two-way HoYoLAB Interactive Map cloud sync using the exact same official endpoints
 * used by upstream `extension/background.js`:
 * - GET  `/v1/map/point/mark_map_point_list`
 * - POST `/v1/map/point/batch_mark_map_point`
 *
 * Security notes:
 * - Session cookies stay strictly in private app SharedPreferences (`MODE_PRIVATE`).
 * - Cookie values are NEVER written to `logcat`.
 */
object HoYoLabCloudSync {

    private const val TAG = "GenshinCloud"
    private const val PREFS_NAME = "genshin_helper_hoyolab_auth"
    private const val KEY_COOKIE = "cookie_header"
    private const val KEY_UID_HINT = "uid_hint"
    private const val KEY_LAST_SYNC_TEXT = "last_sync_text"

    private const val API_BASE = "https://sg-public-api.hoyolab.com/common/map_user/ys_obc"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val cloudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HoYoLabCloudWorker").apply { isDaemon = true }
    }

    private fun keyPrefix(context: Context, profile: AccountProfile = AccountProfileStore.active(context)): String {
        // Keep Main on the original unprefixed keys so existing logins migrate seamlessly.
        return if (profile == AccountProfile.ALT) "alt_" else ""
    }

    fun isSignedIn(context: Context, profile: AccountProfile = AccountProfileStore.active(context)): Boolean {
        val cookie = getCookieHeader(context, profile)
        return cookie.isNotBlank() && hasAuthCookieKeys(cookie)
    }

    fun uidHint(context: Context, profile: AccountProfile = AccountProfileStore.active(context)): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("${keyPrefix(context, profile)}$KEY_UID_HINT", "")
            .orEmpty()
    }

    fun lastSyncText(context: Context, profile: AccountProfile = AccountProfileStore.active(context)): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("${keyPrefix(context, profile)}$KEY_LAST_SYNC_TEXT", "Not signed in")
            .orEmpty()
    }

    fun setLastSyncText(context: Context, text: String, profile: AccountProfile = AccountProfileStore.active(context)) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("${keyPrefix(context, profile)}$KEY_LAST_SYNC_TEXT", text)
            .apply()
    }

    fun getCookieHeader(context: Context, profile: AccountProfile = AccountProfileStore.active(context)): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("${keyPrefix(context, profile)}$KEY_COOKIE", "")
            .orEmpty()
    }

    fun saveCookieHeader(context: Context, cookieHeader: String, profile: AccountProfile = AccountProfileStore.active(context)) {
        val uid = extractUidHint(cookieHeader)
        val pfx = keyPrefix(context, profile)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("${pfx}$KEY_COOKIE", cookieHeader)
            .putString("${pfx}$KEY_UID_HINT", uid)
            .apply()
    }

    fun clearWebViewCookies() {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        } catch (_: Throwable) {
        }
    }

    fun signOut(context: Context, profile: AccountProfile = AccountProfileStore.active(context)) {
        val pfx = keyPrefix(context, profile)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("${pfx}$KEY_COOKIE")
            .remove("${pfx}$KEY_UID_HINT")
            .remove("${pfx}$KEY_LAST_SYNC_TEXT")
            .apply()
        clearWebViewCookies()
        Log.i(TAG, "Signed out of HoYoLAB cloud sync (${profile.label})")
    }

    /**
     * Collects & merges cookies from Android's WebView `CookieManager` across HoYoLAB domains.
     */
    fun collectCookiesFromWebView(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val urls = listOf(
            "https://act.hoyolab.com",
            "https://sg-public-api.hoyolab.com",
            "https://www.hoyolab.com",
            "https://account.hoyolab.com",
        )
        val merged = LinkedHashMap<String, String>()
        for (u in urls) {
            val raw = cm.getCookie(u) ?: continue
            for (part in raw.split(";")) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val k = trimmed.substring(0, eq).trim()
                    val v = trimmed.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) {
                        merged[k] = v
                    }
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun hasAuthCookieKeys(cookieHeader: String): Boolean {
        val keys = setOf("ltoken_v2", "cookie_token_v2", "ltuid_v2", "account_id_v2", "ltoken", "ltuid")
        return cookieHeader.split(";").any { pair ->
            val name = pair.substringBefore('=').trim()
            name in keys && pair.substringAfter('=', "").trim().isNotEmpty()
        }
    }

    private fun extractUidHint(cookieHeader: String): String {
        val uidKeys = listOf("ltuid_v2", "account_id_v2", "ltuid", "account_id")
        for (key in uidKeys) {
            for (pair in cookieHeader.split(";")) {
                val trimmed = pair.trim()
                if (trimmed.startsWith("$key=")) {
                    val valStr = trimmed.substring(key.length + 1).trim()
                    if (valStr.isNotEmpty()) {
                        return if (valStr.length > 4) "···${valStr.takeLast(4)}" else valStr
                    }
                }
            }
        }
        return "Account"
    }

    /**
     * Pulls all marked pin IDs for the given HoYoLAB map IDs using the saved (or provided) cookie.
     */
    fun pullMarkedPins(
        context: Context,
        mapIds: List<Int> = listOf(2),
        cookieOverride: String? = null,
    ): CloudPullResult {
        val cookie = (cookieOverride ?: getCookieHeader(context)).trim()
        if (cookie.isEmpty()) {
            return CloudPullResult(ok = false, loggedIn = false, message = "Not signed in to HoYoLAB")
        }

        val allIds = HashSet<String>()
        for (mid in mapIds) {
            val urlStr = "$API_BASE/v1/map/point/mark_map_point_list?map_id=$mid&app_sn=ys_obc&lang=en-us"
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 15_000
                    setRequestProperty("Cookie", cookie)
                    setRequestProperty("Origin", "https://act.hoyolab.com")
                    setRequestProperty("Referer", "https://act.hoyolab.com/")
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("x-rpc-map_version", "4.5")
                    setRequestProperty("Accept", "application/json")
                }

                val code = conn.responseCode
                val body = readResponseBody(conn, code)
                if (code !in 200..299) {
                    Log.w(TAG, "pullMarkedPins(map=$mid) HTTP $code")
                    return CloudPullResult(ok = false, loggedIn = false, message = "HTTP $code")
                }

                val json = JSONObject(body)
                val retcode = json.optInt("retcode", -1)
                if (retcode != 0) {
                    val msg = json.optString("message", "retcode $retcode")
                    Log.w(TAG, "pullMarkedPins(map=$mid) retcode=$retcode msg=$msg")
                    val stillLoggedIn = retcode != -100 && retcode != 10001
                    return CloudPullResult(ok = false, loggedIn = stillLoggedIn, message = msg)
                }

                val data = json.optJSONObject("data")
                val listArr = data?.optJSONArray("list") ?: data?.optJSONArray("point_list")
                if (listArr != null) {
                    for (i in 0 until listArr.length()) {
                        val item = listArr.opt(i)
                        val pid = when (item) {
                            is JSONObject -> item.optLong("point_id", item.optLong("id", -1L))
                            is Number -> item.toLong()
                            is String -> item.toLongOrNull() ?: -1L
                            else -> -1L
                        }
                        if (pid > 0L) {
                            allIds.add(pid.toString())
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "pullMarkedPins(map=$mid) error: ${t.message}")
                return CloudPullResult(ok = false, loggedIn = true, message = t.message ?: "Network error")
            } finally {
                conn?.disconnect()
            }
        }

        val summary = "Synced ${allIds.size} HoYoLAB pins (${uidHint(context)})"
        setLastSyncText(context, summary)
        Log.i(TAG, "pullMarkedPins OK: ${allIds.size} pins across maps $mapIds")
        return CloudPullResult(ok = true, loggedIn = true, markedPinIds = allIds, message = summary)
    }

    /**
     * Pushes a single pin mark or unmark (`isDelete = true`) to HoYoLAB's cloud asynchronously.
     */
    fun pushMarkPinAsync(
        context: Context,
        mapId: Int,
        pinId: String,
        isDelete: Boolean,
        onDone: (CloudPushResult) -> Unit,
    ) {
        val pidNum = pinId.toLongOrNull()
        if (pidNum == null || pidNum <= 0L) {
            onDone(CloudPushResult(ok = false, loggedIn = isSignedIn(context), message = "Non-numeric pin ID"))
            return
        }
        val cookie = getCookieHeader(context).trim()
        if (cookie.isEmpty()) {
            onDone(CloudPushResult(ok = false, loggedIn = false, message = "Not signed in"))
            return
        }

        cloudExecutor.execute {
            val result = pushMarkPinSync(cookie, mapId, pidNum, isDelete)
            onDone(result)
        }
    }

    private fun pushMarkPinSync(
        cookie: String,
        mapId: Int,
        pointId: Long,
        isDelete: Boolean,
    ): CloudPushResult {
        val urlStr = "$API_BASE/v1/map/point/batch_mark_map_point?app_sn=ys_obc&lang=en-us"
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().apply {
                put("map_id", mapId)
                put("app_sn", "ys_obc")
                put("lang", "en-us")
                put(
                    "list",
                    JSONArray().put(
                        JSONObject().apply {
                            put("point_id", pointId)
                            put("is_delete", isDelete)
                        },
                    ),
                )
            }

            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Cookie", cookie)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Origin", "https://act.hoyolab.com")
                setRequestProperty("Referer", "https://act.hoyolab.com/")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("x-rpc-map_version", "4.5")
                setRequestProperty("Accept", "application/json")
            }

            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(payload.toString())
            }

            val code = conn.responseCode
            val body = readResponseBody(conn, code)
            if (code !in 200..299) {
                Log.w(TAG, "pushMarkPin($pointId, del=$isDelete) HTTP $code")
                return CloudPushResult(ok = false, loggedIn = true, message = "HTTP $code")
            }

            val json = JSONObject(body)
            val retcode = json.optInt("retcode", -1)
            val ok = retcode == 0
            val msg = json.optString("message", if (ok) "OK" else "retcode $retcode")
            if (ok) {
                Log.i(TAG, "Cloud ${if (isDelete) "UNMARK" else "MARK"} pin=$pointId map=$mapId OK")
            } else {
                Log.w(TAG, "Cloud mark pin=$pointId retcode=$retcode msg=$msg")
            }
            CloudPushResult(
                ok = ok,
                loggedIn = retcode != -100 && retcode != 10001,
                message = msg,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "pushMarkPin($pointId) error: ${t.message}")
            CloudPushResult(ok = false, loggedIn = true, message = t.message ?: "Network error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun readResponseBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
    }
}
