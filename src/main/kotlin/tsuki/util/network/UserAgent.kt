package tsuki.util.network

import okhttp3.Headers

fun Headers.Builder.setMobileUserAgent(chromeVersion: () -> String? = { null }): Headers.Builder =
    set("User-Agent", requireNotNull(get("User-Agent")).toMobileUserAgent(chromeVersion))

fun Headers.Builder.setDesktopUserAgent(chromeVersion: () -> String? = { null }): Headers.Builder =
    set("User-Agent", requireNotNull(get("User-Agent")).toDesktopUserAgent(chromeVersion))

fun String.toMobileUserAgent(chromeVersion: () -> String? = { null }): String = when {
    "Chrome/" in this || "Chromium/" in this || "Edg/" in this -> {
        when {
            "Android" in this && "Mobile" in this -> this
            "Android" in this -> replacePlatform("(Linux; Android 10; K)").withMobileSafari()
            else -> (chromeVersion()?.let(::windowsChrome) ?: this)
                .replacePlatform("(Linux; Android 10; K)")
                .withMobileSafari()
                .replace(" Edg/", " EdgA/")
        }
    }
    "Firefox/" in this -> {
        val rv = FIREFOX_RV.find(this)?.groupValues?.get(1)
        when {
            "Android" in platformToken() && "Mobile" in platformToken() -> this
            rv != null -> replacePlatform("(Android 10; Mobile; rv:$rv)")
                .replace(GECKO, "Gecko/$rv")
            else -> this
        }
    }
    "Safari/" in this || "AppleWebKit/" in this -> {
        if ("iPhone" in platformToken()) this else {
            val iphone = replacePlatform("(iPhone; CPU iPhone OS ${iosVersion()} like Mac OS X)")
            when {
                " Mobile/" in iphone -> iphone
                SAFARI.containsMatchIn(iphone) -> iphone.replace(SAFARI, " Mobile/15E148 Safari/604.1")
                else -> "$iphone Mobile/15E148"
            }
        }
    }
    else -> chromeVersion()?.let(::windowsChrome)?.replacePlatform("(Linux; Android 10; K)")?.withMobileSafari() ?: this
}

fun String.toDesktopUserAgent(chromeVersion: () -> String? = { null }): String = when {
    "Android" !in platformToken() && "Mobile" !in platformToken() -> this
    "Chrome/" in this || "Chromium/" in this || "Edg" in this -> {
        replacePlatform("(Windows NT 10.0; Win64; x64)")
            .replace(" Mobile Safari/", " Safari/")
            .replace(WEBVIEW_VERSION, "")
            .replace(" EdgA/", " Edg/")
    }
    "Firefox/" in this -> {
        val rv = FIREFOX_RV.find(this)?.groupValues?.get(1)
        if (rv == null) this else replacePlatform("(Windows NT 10.0; Win64; x64; rv:$rv)")
            .replace(GECKO, "Gecko/20100101")
    }
    "Safari/" in this || "AppleWebKit/" in this -> replacePlatform("(Macintosh; Intel Mac OS X 10_15_7)")
        .replace(MOBILE_BUILD, "")
        .replace(SAFARI, " Safari/605.1.15")
    else -> chromeVersion()?.let(::windowsChrome) ?: this
}

private fun String.platformToken() = PLATFORM.find(this)?.value.orEmpty()
private fun String.replacePlatform(platform: String) = replaceFirst(PLATFORM, platform)
private fun String.withMobileSafari() = replaceFirst(" Safari/", " Mobile Safari/")
private fun windowsChrome(version: String) =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version.0.0.0 Safari/537.36"

private fun String.iosVersion(): String {
    IOS_VERSION.find(platformToken())?.let { return it.groupValues[1] }
    val match = SAFARI_VERSION.find(this) ?: return "18_6"
    val major = match.groupValues[1].toIntOrNull() ?: return "18_6"
    return if (major < 26) "${match.groupValues[1]}_${match.groupValues[2]}" else "18_6"
}

private val PLATFORM = Regex("""\([^)]*\)""")
private val FIREFOX_RV = Regex("""rv:([^;)]+)""")
private val GECKO = Regex("""Gecko/[^\s]+""")
private val WEBVIEW_VERSION = Regex("""Version/[\d.]+ (?=Chrome/)""")
private val SAFARI = Regex(""" Safari/[\d.]+$""")
private val MOBILE_BUILD = Regex(""" Mobile/\w+""")
private val IOS_VERSION = Regex("""OS (\d+(?:_\d+)*) like""")
private val SAFARI_VERSION = Regex("""Version/(\d+)\.(\d+)""")
