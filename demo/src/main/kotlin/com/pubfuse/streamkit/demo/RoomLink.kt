package com.pubfuse.streamkit.demo

import java.net.URI
import java.net.URLDecoder

/** A Stream Kit room link: https://streamkit.pubfuse.com/join#u=<signal URL>&t=<token>&r=<room>&m=<role>. */
data class RoomLink(val url: String, val token: String, val room: String, val role: String) {
    val canPublish get() = role != "viewer"

    companion object {
        fun parse(text: String): RoomLink? {
            val fields = text.trim().substringAfter('#', "").split('&').mapNotNull {
                val (key, value) = it.split('=', limit = 2).takeIf { p -> p.size == 2 } ?: return@mapNotNull null
                key to (runCatching { URLDecoder.decode(value, "UTF-8") }.getOrNull() ?: return null)
            }.toMap()
            val url = fields["u"] ?: return null
            val token = fields["t"]?.takeIf { it.isNotEmpty() } ?: return null
            // Anyone can make a link, so never send this phone's camera anywhere but to Stream Kit.
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.scheme != "wss" || uri.host?.endsWith(".pubfuse.com") != true) return null
            return RoomLink(url, token, fields["r"].orEmpty(), fields["m"] ?: "viewer")
        }
    }
}
