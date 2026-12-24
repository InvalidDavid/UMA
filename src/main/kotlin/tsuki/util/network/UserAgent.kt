package tsuki.util.network

import okhttp3.Headers

/**
 * Changes a known browser User-Agent to its phone equivalent.
 *
 * [chromeVersion] supplies a fallback Chrome version when the input is not a recognized browser.
 */
fun Headers.Builder.setMobileUserAgent(chromeVersion: () -> String? = { null }): Headers.Builder =
    set("User-Agent", requireNotNull(get("User-Agent")).toMobileUserAgent(chromeVersion))

/**
 * Changes a known mobile browser User-Agent to its desktop equivalent.
 *
 * [chromeVersion] supplies a fallback Chrome version when the input is not a recognized browser.
 */
fun Headers.Builder.setDesktopUserAgent(chromeVersion: () -> String? = { null }): Headers.Builder =
    set("User-Agent", requireNotNull(get("User-Agent")).toDesktopUserAgent(chromeVersion))

/**
 * Rewrites this browser User-Agent for a phone. If it cannot be identified, uses the Chrome version returned by
 * [chromeVersion], or keeps this value when the provider returns `null`.
 */
fun String.toMobileUserAgent(chromeVersion: () -> String? = { null }): String =
    when (browser()) {
        Browser.CHROMIUM -> chromeOnPhone()
        Browser.FIREFOX -> firefoxOnPhone() ?: fallbackMobile(chromeVersion)
        Browser.WEBKIT -> safariOnIphone()
        null -> fallbackMobile(chromeVersion)
    }

/**
 * Rewrites this browser User-Agent for a desktop. If it cannot be identified, uses the Chrome version returned by
 * [chromeVersion], or keeps this value when the provider returns `null`.
 */
fun String.toDesktopUserAgent(chromeVersion: () -> String? = { null }): String =
    when (browser()) {
        Browser.CHROMIUM -> chromeOnWindows()
        Browser.FIREFOX -> firefoxOnWindows()
        Browser.WEBKIT -> safariOnMac()
        null -> chromeVersion()?.let(::windowsChrome) ?: this
    } ?: (chromeVersion()?.let(::windowsChrome) ?: this)

private enum class Browser {
    CHROMIUM,
    FIREFOX,
    WEBKIT,
}

private fun String.browser(): Browser? {
    val platform = platformToken()
    if (platform.isEmpty()) return null

    return when {
        ("iPhone" in platform || "iPad" in platform || "iPod" in platform) &&
            ("AppleWebKit/" in this || "FxiOS/" in this || "CriOS/" in this) -> Browser.WEBKIT
        "Chrome/" in this || "Chromium/" in this || "Edg/" in this || "EdgA/" in this ||
            "CriOS/" in this || "OPR/" in this -> Browser.CHROMIUM
        "Firefox/" in this -> Browser.FIREFOX
        "Safari/" in this || "AppleWebKit/" in this -> Browser.WEBKIT
        else -> null
    }
}

private fun String.chromeOnPhone(): String = when {
    "Android" in platformToken() && "Mobile" in this -> this
    "Android" in platformToken() -> withMobileSafari()
    else -> replacePlatform("(Linux; Android 10; K)")
        .withMobileSafari()
        .replace(" Edg/", " EdgA/")
}

private fun String.chromeOnWindows(): String = if (
    "Android" !in platformToken() && "Mobile" !in this
) {
    this
} else {
    replacePlatform("(Windows NT 10.0; Win64; x64)")
        .replace(" Mobile Safari/", " Safari/")
        .replace(WEBVIEW_VERSION, "")
        .replace(" EdgA/", " Edg/")
}

private fun String.firefoxOnPhone(): String? {
    val platform = platformToken()
    if (platform.startsWith("(Android") && "Mobile" in platform) return this
    val version = FIREFOX_RV.find(this)?.groupValues?.get(1) ?: return null
    return replacePlatform("(Android 10; Mobile; rv:$version)")
        .replace(GECKO, "Gecko/$version")
}

private fun String.firefoxOnWindows(): String? {
    if ("Android" !in platformToken()) return this
    val version = FIREFOX_RV.find(this)?.groupValues?.get(1) ?: return null
    return replacePlatform("(Windows NT 10.0; Win64; x64; rv:$version)")
        .replace(GECKO, "Gecko/20100101")
}

private fun String.safariOnIphone(): String {
    if ("iPhone" in platformToken()) return this
    val iphone = replacePlatform("(iPhone; CPU iPhone OS ${iosVersion()} like Mac OS X)")
    return when {
        " Mobile/" in iphone -> iphone
        SAFARI.containsMatchIn(iphone) -> iphone.replace(SAFARI, " Mobile/15E148 Safari/604.1")
        else -> "$iphone Mobile/15E148"
    }
}

private fun String.safariOnMac(): String = if ("Macintosh" in platformToken()) {
    this
} else {
    replacePlatform("(Macintosh; Intel Mac OS X 10_15_7)")
        .replace(MOBILE_BUILD, "")
        .replace(SAFARI, " Safari/605.1.15")
}

private fun String.fallbackMobile(chromeVersion: () -> String?): String =
    chromeVersion()?.let(::windowsChrome)
        ?.replacePlatform("(Linux; Android 10; K)")
        ?.withMobileSafari()
        ?: this

private fun String.platformToken() = PLATFORM.find(this)?.value.orEmpty()

private fun String.replacePlatform(platform: String) = replaceFirst(PLATFORM, platform)

private fun String.withMobileSafari() = replaceFirst(" Safari/", " Mobile Safari/")

private fun windowsChrome(version: String) =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$version.0.0.0 Safari/537.36"

private fun String.iosVersion(): String {
    IOS_VERSION.find(platformToken())?.let { return it.groupValues[1] }
    val version = SAFARI_VERSION.find(this) ?: return "18_6"
    val major = version.groupValues[1].toIntOrNull() ?: return "18_6"
    return if (major < 26) "${version.groupValues[1]}_${version.groupValues[2]}" else "18_6"
}

private val PLATFORM = Regex("""\([^)]*\)""")
private val FIREFOX_RV = Regex("""rv:([^;)]+)""")
private val GECKO = Regex("""Gecko/[^\s]+""")
private val WEBVIEW_VERSION = Regex("""Version/[\d.]+ (?=Chrome/)""")
private val SAFARI = Regex(""" Safari/[\d.]+$""")
private val MOBILE_BUILD = Regex(""" Mobile/\w+""")
private val IOS_VERSION = Regex("""OS (\d+(?:_\d+)*) like""")
private val SAFARI_VERSION = Regex("""Version/(\d+)\.(\d+)""")
