package io.geph.android

import android.net.Uri
import android.webkit.WebResourceResponse
import android.util.Base64
import java.security.MessageDigest

internal object WebSecurity {
    fun isTrusted(uri: Uri): Boolean = wellFormed(uri) && uri.scheme?.lowercase() == "https" &&
        uri.host?.lowercase() == "appassets.androidplatform.net" &&
        uri.userInfo == null && (uri.port == -1 || uri.port == 443)

    private fun wellFormed(uri: Uri): Boolean = runCatching { java.net.URI(uri.toString()).host != null }.getOrDefault(false)

    fun isAsset(uri: Uri): Boolean = isTrusted(uri) &&
        (uri.path == "/init.js" || uri.path?.startsWith("/htmlbuild/") == true) &&
        uri.path?.split('/')?.none { it == "." || it == ".." || it.contains('\\') } == true

    fun isDocument(uri: Uri): Boolean = isTrusted(uri) && uri.path == "/htmlbuild/index.html"
    fun isExternal(uri: Uri): Boolean = wellFormed(uri) && uri.scheme?.lowercase() in setOf("http", "https") &&
        !uri.host.isNullOrBlank() && uri.userInfo == null && !isTrusted(uri)

    fun blocked() = WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), byteArrayOf().inputStream())

    // Vite's legacy loader includes a small inline bootstrap. Authorize only the
    // exact scripts from the packaged document, never arbitrary inline content.
    fun contentPolicy(html: String): String {
        val hashes = Regex("<script\\b[^>]*>([\\s\\S]*?)</script>", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1] }.filter { it.isNotBlank() }.map {
                "'sha256-" + Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()), Base64.NO_WRAP) + "'"
            }.joinToString(" ")
        return "default-src 'none'; script-src 'self' $hashes; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'none'; frame-src 'none'; child-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"
    }
}
