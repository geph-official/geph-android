package io.geph.android

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class WebSecurityTest {
    @Test fun acceptsOnlyExactOriginAndDocument() {
        for (url in listOf("https://appassets.androidplatform.net/htmlbuild/index.html", "https://APPASSETS.ANDROIDPLATFORM.NET:443/htmlbuild/index.html#settings")) {
            assertTrue(url, WebSecurity.isDocument(Uri.parse(url)))
        }
        for (url in listOf(
            "https://evil.test/appassets.androidplatform.net", "https://evil.test/?appassets.androidplatform.net",
            "https://evil.test/#appassets.androidplatform.net", "https://appassets.androidplatform.net.evil.test/",
            "https://appassets.androidplatform.net@evil.test/", "https://evil@appassets.androidplatform.net/",
            "http://appassets.androidplatform.net/", "https://appassets.androidplatform.net:444/",
            "file:///htmlbuild/index.html", "javascript:alert(1)", "data:text/html,test",
            "https://appassets.androidplatform.net\\@evil.test/"
        )) assertFalse(url, WebSecurity.isTrusted(Uri.parse(url)))
        assertFalse(WebSecurity.isDocument(Uri.parse("https://appassets.androidplatform.net/init.js")))
    }
    @Test fun onlyServesUiAssets() {
        assertTrue(WebSecurity.isAsset(Uri.parse("https://appassets.androidplatform.net/init.js")))
        assertTrue(WebSecurity.isAsset(Uri.parse("https://appassets.androidplatform.net/htmlbuild/assets/ui.js")))
        for (path in listOf("/default-config.yaml", "/htmlbuild/../default-config.yaml", "/htmlbuild/%2e%2e/default-config.yaml"))
            assertFalse(path, WebSecurity.isAsset(Uri.parse("https://appassets.androidplatform.net$path")))
    }
    @Test fun externalUrlsRequireWebSchemes() {
        assertTrue(WebSecurity.isExternal(Uri.parse("https://geph.io/billing/login_secret?secret=test")))
        for (url in listOf("intent://test", "javascript:alert(1)", "file:///tmp/test", "https://user@geph.io/", "https:///bad"))
            assertFalse(url, WebSecurity.isExternal(Uri.parse(url)))
    }
    @Test fun policyAuthorizesOnlyPackagedBootstrap() {
        val policy = WebSecurity.contentPolicy("<script>test()</script>")
        assertTrue(policy.contains("'sha256-"))
        assertTrue(policy.contains("frame-src 'none'"))
        assertFalse(policy.substringBefore("style-src").contains("unsafe-inline"))
        assertFalse(policy.contains("unsafe-eval"))
        assertEquals(403, WebSecurity.blocked().statusCode)
    }
    @Test fun removesCredentialsFromOldAndNewLogs() {
        val secret = "812345678901234567890123"
        for (line in listOf("SECRET: $secret", "cache_$secret", "starting with { credentials: $secret }", "daemon rpc: test", "https://geph.io/login?secret=$secret", "Authorization: Bearer abcdef", "password=abcdef")) {
            val redacted = SafeLog.redact(line)
            assertFalse(redacted.contains(secret))
            assertFalse(redacted.contains("abcdef"))
        }
        assertEquals("Connected to engine", SafeLog.redact("Connected to engine"))
    }
}
