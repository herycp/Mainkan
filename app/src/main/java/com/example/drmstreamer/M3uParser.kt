package com.example.drmstreamer

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64

data class M3uChannel(
    val title: String,
    val groupTitle: String? = null,
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val drmScheme: String? = null, // "clearkey" atau "widevine"
    val licenseUri: String? = null,
    val clearKeyJson: String? = null
)

object M3uParser {

    fun parse(content: String): List<M3uChannel> {
        val channels = mutableListOf<M3uChannel>()

        var currentTitle = "Stream"
        var currentGroup: String? = null
        val kodiProps = mutableMapOf<String, String>()
        val headers = mutableMapOf<String, String>()

        fun resetPending() {
            currentTitle = "Stream"
            currentGroup = null
            kodiProps.clear()
            headers.clear()
        }

        content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    currentTitle = line.substringAfter(",", "Stream").trim().ifEmpty { "Stream" }
                    currentGroup = extractAttribute(line, "group-title")
                    extractExtInfHeaders(line).forEach { (k, v) -> headers[k] = v }
                }

                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val raw = line.substringAfter(":", "").trim()
                    val eqIdx = raw.indexOf('=')
                    if (eqIdx > 0) {
                        val key = raw.substring(0, eqIdx).trim().lowercase()
                        val value = raw.substring(eqIdx + 1).trim()
                        kodiProps[key] = value

                        if (key == "inputstream.adaptive.stream_headers") {
                            parseStreamHeaders(value).forEach { (hk, hv) -> headers[hk] = hv }
                        }
                    }
                }

                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val raw = line.substringAfter(":", "").trim()
                    val eqIdx = raw.indexOf('=')
                    if (eqIdx > 0) {
                        val optKey = raw.substring(0, eqIdx).trim().lowercase()
                        val optVal = raw.substring(eqIdx + 1).trim()
                        when (optKey) {
                            "http-user-agent" -> headers["User-Agent"] = optVal
                            "http-referrer", "http-referer" -> headers["Referer"] = optVal
                            "http-cookie" -> headers["Cookie"] = optVal
                        }
                    }
                }

                line.startsWith("#") -> {
                    // Tag komentar/metadata M3U lain diabaikan
                }

                else -> {
                    val rawLicenseType = kodiProps["inputstream.adaptive.license_type"]?.lowercase()
                    val rawLicenseKey = kodiProps["inputstream.adaptive.license_key"]

                    val drmScheme = when {
                        rawLicenseType?.contains("clearkey") == true -> "clearkey"
                        rawLicenseType?.contains("widevine") == true -> "widevine"
                        !rawLicenseKey.isNullOrBlank() &&
                            !rawLicenseKey.startsWith("http://", true) &&
                            !rawLicenseKey.startsWith("https://", true) -> "clearkey"
                        !rawLicenseKey.isNullOrBlank() -> "widevine"
                        else -> null
                    }

                    var licenseUri: String? = null
                    var clearKeyJson: String? = null

                    if (!rawLicenseKey.isNullOrBlank()) {
                        if (rawLicenseKey.startsWith("http://", true) || rawLicenseKey.startsWith("https://", true)) {
                            licenseUri = rawLicenseKey
                        } else if (drmScheme == "clearkey") {
                            clearKeyJson = buildClearKeyJson(rawLicenseKey)
                        }
                    }

                    channels.add(
                        M3uChannel(
                            title = currentTitle,
                            groupTitle = currentGroup,
                            streamUrl = line,
                            headers = headers.toMap(),
                            drmScheme = drmScheme,
                            licenseUri = licenseUri,
                            clearKeyJson = clearKeyJson
                        )
                    )
                    resetPending()
                }
            }
        }

        return channels
    }

    private fun extractAttribute(extInfLine: String, attrName: String): String? {
        val pattern = Regex("""${Regex.escape(attrName)}=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        return pattern.find(extInfLine)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun extractExtInfHeaders(extInfLine: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val attrRegex = Regex("""([a-zA-Z0-9_-]+)=["']([^"']*)["']""")
        attrRegex.findAll(extInfLine).forEach { match ->
            val attrName = match.groupValues[1].lowercase()
            val attrVal = match.groupValues[2]
            if (attrVal.isNotEmpty()) {
                when (attrName) {
                    "http-user-agent", "user-agent" -> result["User-Agent"] = attrVal
                    "http-referrer", "http-referer", "referer" -> result["Referer"] = attrVal
                    "http-cookie", "cookie" -> result["Cookie"] = attrVal
                }
            }
        }
        return result
    }

    private fun parseStreamHeaders(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val parts = raw.split("&", ";", "\n").map { it.trim() }.filter { it.isNotEmpty() }
        for (part in parts) {
            val sep = if (part.contains("=")) "=" else ":"
            val idx = part.indexOf(sep)
            if (idx > 0) {
                val k = part.substring(0, idx).trim()
                val v = URLDecoder.decode(part.substring(idx + 1).trim(), "UTF-8")
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    result[k] = v
                }
            }
        }
        return result
    }

    private fun buildClearKeyJson(rawKey: String): String? {
        val trimmed = rawKey.trim()
        if (trimmed.startsWith("{")) return trimmed

        val parts = trimmed.split(":")
        if (parts.size == 2) {
            val kidB64 = hexToBase64Url(parts[0].trim())
            val keyB64 = hexToBase64Url(parts[1].trim())
            if (kidB64 != null && keyB64 != null) {
                val keyObj = JSONObject().apply {
                    put("kty", "oct")
                    put("kid", kidB64)
                    put("k", keyB64)
                }
                return JSONObject().apply {
                    put("keys", JSONArray().put(keyObj))
                    put("type", "temporary")
                }.toString()
            }
        }
        return null
    }

    private fun hexToBase64Url(hex: String): String? {
        val clean = hex.replace("-", "").trim()
        if (clean.length != 32 || !clean.matches(Regex("[0-9a-fA-F]{32}"))) return null
        val bytes = ByteArray(16) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
