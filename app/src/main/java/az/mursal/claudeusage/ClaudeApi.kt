package az.mursal.claudeusage

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import kotlin.math.roundToInt

/**
 * Reads the same data as claude.ai → Settings → Usage.
 *
 * NOTE: this is claude.ai's internal web endpoint, not a public API. Anthropic can change it
 * at any time; if the widget starts showing "Unexpected response", check this file first.
 */
object ClaudeApi {

    sealed interface Result {
        data class Ok(val fiveHour: UsageWindow, val weekly: UsageWindow, val resets: FreeResets?) : Result
        data object AuthExpired : Result
        data class Failed(val message: String) : Result
    }

    sealed interface DeviceResult {
        data class Found(val device: RemoteDevice) : DeviceResult
        data object None : DeviceResult
        data object Failed : DeviceResult
    }

    private const val TIMEOUT_MS = 15_000

    fun fetchDevice(credentials: Credentials): DeviceResult {
        val url = URL("https://claude.ai/api/organizations/${credentials.orgId}/cowork/remote_devices")
        val conn = url.openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Cookie", credentials.cookie)
            conn.setRequestProperty("User-Agent", credentials.userAgent)
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return DeviceResult.Failed
            parseDevices(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: IOException) {
            DeviceResult.Failed
        } catch (e: JSONException) {
            DeviceResult.Failed
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseDevices(body: String): DeviceResult {
        val root = JSONObject(body)
        val list = root.getJSONArray("devices")
        val defaultId = root.optJSONObject("default_device")?.optString("id")?.takeIf { it.isNotBlank() }
        val devices = (0 until list.length()).mapNotNull { i ->
            val d = list.optJSONObject(i) ?: return@mapNotNull null
            if (!d.isNull("revoked_at")) return@mapNotNull null
            val id = d.optString("id")
            val name = d.optString("display_name").takeIf { !d.isNull("display_name") && it.isNotBlank() }
                ?: return@mapNotNull null
            val seen = d.optString("last_seen_at").takeIf { !d.isNull("last_seen_at") && it.isNotBlank() }
                ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
            id to RemoteDevice(name, seen)
        }
        val chosen = devices.firstOrNull { it.first == defaultId }?.second
            ?: devices.maxByOrNull { it.second.lastSeenAt ?: 0L }?.second
        return chosen?.let { DeviceResult.Found(it) } ?: DeviceResult.None
    }

    /** Blocking; call off the main thread. */
    fun fetchUsage(credentials: Credentials): Result {
        // cedar_ember=1 adds the free limit resets block, exactly as the claude.ai usage page requests it.
        val url = URL("https://claude.ai/api/organizations/${credentials.orgId}/usage?cedar_ember=1&skip_spend=1")
        val conn = url.openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Cookie", credentials.cookie)
            // Must match the WebView that obtained the cookies, or Cloudflare may reject them.
            conn.setRequestProperty("User-Agent", credentials.userAgent)
            conn.setRequestProperty("Accept", "application/json")

            when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK ->
                    parse(conn.inputStream.bufferedReader().use { it.readText() })
                // 401/403: session expired, or a Cloudflare challenge. Both are fixed by signing in
                // again in the WebView. 3xx: redirected to the login page.
                401, 403, in 300..399 -> Result.AuthExpired
                429 -> Result.Failed("Rate limited, will retry")
                else -> Result.Failed("Server error ($code)")
            }
        } catch (e: IOException) {
            Result.Failed("Offline")
        } catch (e: JSONException) {
            Result.Failed("Unexpected response")
        } finally {
            conn.disconnect()
        }
    }

    /** Expected shape: {"five_hour":{"utilization":42.5,"resets_at":"2026-03-23T13:00:00.886839+00:00"},"seven_day":{...}} */
    internal fun parse(body: String): Result.Ok {
        val root = JSONObject(body)
        if (!root.has("five_hour") && !root.has("seven_day")) {
            throw JSONException("Missing usage windows")
        }
        return Result.Ok(
            fiveHour = parseWindow(root.optJSONObject("five_hour")),
            weekly = parseWindow(root.optJSONObject("seven_day")),
            resets = parseResets(root.optJSONObject("cedar_ember")),
        )
    }

    /**
     * {"cedar_ember":{"grants":[{"resets_left":1,"ends_at":"2026-12-10T22:00:00+00:00","paused":false,...}]}}
     * Undocumented field names: any surprise yields null (row hidden) instead of failing the fetch.
     */
    private fun parseResets(obj: JSONObject?): FreeResets? = runCatching {
        val grants = obj?.optJSONArray("grants") ?: return null
        var count = 0
        var earliest: Long? = null
        for (i in 0 until grants.length()) {
            val g = grants.optJSONObject(i) ?: continue
            val left = g.optInt("resets_left", 0)
            if (left <= 0 || g.optBoolean("paused", false)) continue
            count += left
            val ends = g.optString("ends_at").takeIf { !g.isNull("ends_at") && it.isNotBlank() }
                ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
            if (ends != null && (earliest == null || ends < earliest)) earliest = ends
        }
        FreeResets(count, earliest)
    }.getOrNull()

    private fun parseWindow(obj: JSONObject?): UsageWindow {
        if (obj == null) return UsageWindow(percent = null, resetsAt = null)

        val utilization = if (obj.isNull("utilization")) Double.NaN else obj.optDouble("utilization")
        val percent = if (utilization.isNaN()) null else utilization.roundToInt().coerceIn(0, 100)

        val resetsAt = obj.optString("resets_at")
            .takeIf { !obj.isNull("resets_at") && it.isNotBlank() }
            ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

        return UsageWindow(percent, resetsAt)
    }
}
