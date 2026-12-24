package tsuki.util.network

import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NetworkUtilityTest {
    @Test
    fun `fetch tag retains kind and initiating page`() {
        val request = Request.Builder()
            .url("https://api.example.test/data")
            .fetch(Fetch.XHR.from("https://reader.example.test/chapter"))
            .build()

        assertEquals(Fetch.Kind.XHR, request.kind)
        assertEquals("https://reader.example.test/chapter", request.tag(Fetch::class.java)?.from)
    }

    @Test
    fun `chromium user agent changes between desktop and phone`() {
        val desktop =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        val phone =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        assertEquals(phone, desktop.toMobileUserAgent())
        assertEquals(desktop, phone.toDesktopUserAgent())
    }

    @Test
    fun `firefox user agent changes platform and gecko token`() {
        val desktop =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:120.0) Gecko/20100101 Firefox/120.0"
        val phone =
            "Mozilla/5.0 (Android 10; Mobile; rv:120.0) Gecko/120.0 Firefox/120.0"

        assertEquals(phone, desktop.toMobileUserAgent())
        assertEquals(desktop, phone.toDesktopUserAgent())
    }

    @Test
    fun `safari user agent changes platform and mobile build token`() {
        val desktop =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
        val phone =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

        assertEquals(phone, desktop.toMobileUserAgent())
        assertEquals(desktop, phone.toDesktopUserAgent())
    }
}
