package com.example.safestreamchat.security

import android.net.Uri

object SecurityGuards {

    private val youtubeHosts = setOf(
        "youtube.com",
        listOf("www", "youtube", "com").joinToString("."),
        listOf("m", "youtube", "com").joinToString("."),
        "youtu.be"
    )
    private val twitchHosts = setOf(
        "twitch.tv",
        listOf("www", "twitch", "tv").joinToString("."),
        listOf("m", "twitch", "tv").joinToString(".")
    )

    private val asciiHostRegex = Regex("^[a-z0-9.]{4,50}$")
    private val safeIdRegex = Regex("^[a-zA-Z0-9_-]{3,45}$")
    private val extractHttpsRegex = Regex("https://[a-zA-Z0-9./?=&_%-]{10,220}", RegexOption.IGNORE_CASE)

    private val dangerousUnicodeRegex = Regex(
        "[\\p{Cc}\\p{Cf}\\p{Co}\\p{Cn}\\p{Mn}\\p{Me}\\u202A-\\u202E\\u2066-\\u2069]"
    )
    private val multiSpaceRegex = Regex("\\s+")

    private fun extractSingleHttpsUrl(rawInput: String): String? {
        val limited = rawInput.take(1000)
        return extractHttpsRegex.find(limited)?.value
    }
    fun parseYoutubeUrl(rawInput: String): String? {
        val cleanedUrl = extractSingleHttpsUrl(rawInput) ?: return null
        val uri = try { Uri.parse(cleanedUrl) } catch (_: Exception) { return null }

        if (uri.scheme?.lowercase() != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (!asciiHostRegex.matches(host) || host !in youtubeHosts) return null

        val segments = uri.pathSegments ?: emptyList()
        val id = when {
            host == "youtu.be" -> segments.firstOrNull()
            uri.path?.startsWith("/watch") == true -> uri.getQueryParameter("v")
            segments.size >= 2 && segments[0] == "live" -> segments[1]
            segments.size >= 2 && segments[0] == "shorts" -> segments[1]
            else -> null
        }
        return if (id != null && safeIdRegex.matches(id)) id else null
    }

    fun parseTwitchUrl(rawInput: String): String? {
        val cleanedUrl = extractSingleHttpsUrl(rawInput) ?: return null
        val uri = try { Uri.parse(cleanedUrl) } catch (_: Exception) { return null }

        if (uri.scheme?.lowercase() != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (!asciiHostRegex.matches(host) || host !in twitchHosts) return null

        val channel = uri.pathSegments?.firstOrNull()?.lowercase() ?: return null
        val blocked = setOf("directory", "videos", "settings", "subscriptions", "inventory", "downloads", "moderator")
        if (channel in blocked) return null

        return if (safeIdRegex.matches(channel)) channel else null
    }

    private fun sanitizeBase(raw: String, maxChars: Int): String {
        val preCut = raw.take(maxChars * 2)
        return preCut
            .replace(dangerousUnicodeRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()
            .take(maxChars)
    }

    fun cleanTwitchMessage(raw: String): String = sanitizeBase(raw, maxChars = 520)
    fun cleanYoutubeMessage(raw: String): String = sanitizeBase(raw, maxChars = 220)

    fun cleanAuthorName(raw: String): String {
        val clean = sanitizeBase(raw, maxChars = 35)
        if (clean.equals("СИСТЕМА", ignoreCase = true) || clean.startsWith("[APP]")) {
            return ""
        }
        return clean
    }
}