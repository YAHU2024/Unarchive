package com.unarchive.android.editor

import java.net.URI

object NoteLinkPolicy {
    private val bareDomain = Regex(
        "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})",
        RegexOption.IGNORE_CASE,
    )

    /** Only destinations entered in the link command are normalized. */
    fun normalizeInput(input: String): String? {
        if (input.any { it.isISOControl() }) return null
        val value = input.trim()
        val authority = value.takeWhile { it != '/' && it != '?' && it != '#' }
        val port = authority.substringAfter(':', "").toIntOrNull()
        val candidate = if (bareDomain.matches(authority.substringBefore(':')) &&
            (':' !in authority || port != null && port in 1..65535)) {
            "https://$value"
        } else value
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return candidate.takeIf(::isAllowed)
    }

    fun isAllowed(destination: String): Boolean {
        if (destination.isBlank() || destination.any { it.isISOControl() }) return false
        if (destination.startsWith("#")) return destination.length > 1
        val uri = runCatching { URI(destination) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> !uri.host.isNullOrBlank() && uri.rawUserInfo == null
            "bilibili" -> uri.host == "video" && uri.rawQuery?.contains("bvid=") == true
            else -> false
        }
    }
}
