package tsuki.util

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import tsuki.MangaLoaderContext
import java.lang.reflect.Proxy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Runs a source script in a temporary Android WebView and polls for its result.
 *
 * The WebView is created and used on Android's main thread, then destroyed when evaluation completes or is cancelled.
 * Callers must apply their own timeout. Construction fails when the context does not expose an Android context.
 *
 * @param context parser context that provides the Android context
 */
internal class PersistentWebView(context: MangaLoaderContext) {
    private val androidContext = findAndroidContext(context)
        ?: throw UnsupportedOperationException("Android context is unavailable")
    private val androidContextClass = Class.forName("android.content.Context", false, context.javaClass.classLoader)
    private val webViewClass = Class.forName("android.webkit.WebView", false, context.javaClass.classLoader)
    private val handler = createMainThreadHandler(context.javaClass.classLoader)

    /**
     * Loads a blank document at [baseUrl], evaluates [startScript] once, then polls [resultScript] until it is nonblank.
     *
     * The document's origin is [baseUrl], so relative JavaScript requests use that origin. JavaScript and DOM storage
     * are enabled. The returned string is the value received from `evaluateJavascript`.
     *
     * @param baseUrl base URL and origin for the blank WebView document
     * @param startScript script evaluated once after the document is ready
     * @param resultScript script evaluated repeatedly until it returns a nonblank value
     */
    suspend fun evaluateJsUntil(
        baseUrl: String,
        startScript: String,
        resultScript: String,
    ): String {
        val webView = onMain { webViewClass.getConstructor(androidContextClass).newInstance(androidContext) }

        try {
            onMain {
                val settings = webViewClass.getMethod("getSettings").invoke(webView)
                settings.javaClass.getMethod("setJavaScriptEnabled", Boolean::class.javaPrimitiveType!!)
                    .invoke(settings, true)
                settings.javaClass.getMethod("setDomStorageEnabled", Boolean::class.javaPrimitiveType!!)
                    .invoke(settings, true)
                webViewClass.getMethod(
                    "loadDataWithBaseURL",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                ).invoke(webView, baseUrl, " ", "text/html", "UTF-8", null)
            }

            while (evaluateJs(webView, "document.readyState") != "complete") {
                delay(50L)
            }
            evaluateJs(webView, startScript)
            while (true) {
                evaluateJs(webView, resultScript)
                    ?.takeIf(String::isNotBlank)
                    ?.let { return it }
                delay(100L)
            }
        } finally {
            withContext(NonCancellable) {
                onMain {
                    webViewClass.getMethod("stopLoading").invoke(webView)
                    webViewClass.getMethod("destroy").invoke(webView)
                }
            }
        }
    }

    private suspend fun evaluateJs(webView: Any, script: String): String? =
        suspendCancellableCoroutine { continuation ->
            postToMainAction(continuation) {
                val callbackClass = Class.forName("android.webkit.ValueCallback", false, webViewClass.classLoader)
                val callback = Proxy.newProxyInstance(
                    callbackClass.classLoader,
                    arrayOf(callbackClass),
                ) { _, method, args ->
                    if (method.name == "onReceiveValue" && continuation.isActive) {
                        try {
                            continuation.resume(decodeJsValue(args?.firstOrNull() as? String))
                        } catch (error: Throwable) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    }
                    null
                }
                webViewClass.getMethod("evaluateJavascript", String::class.java, callbackClass)
                    .invoke(webView, script, callback)
            }
        }

    private fun postToMainAction(continuation: CancellableContinuation<*>, block: () -> Unit) {
        val accepted = handler.javaClass.getMethod("post", Runnable::class.java).invoke(
            handler,
            Runnable {
                if (!continuation.isActive) return@Runnable
                try {
                    block()
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            },
        ) as Boolean
        if (!accepted && continuation.isActive) {
            continuation.resumeWithException(IllegalStateException("Android main thread rejected WebView work"))
        }
    }

    private suspend fun <T> onMain(block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            postToMain(continuation, block)
        }

    private fun <T> postToMain(continuation: CancellableContinuation<T>, block: () -> T) {
        val accepted = handler.javaClass.getMethod("post", Runnable::class.java).invoke(
            handler,
            Runnable {
                if (!continuation.isActive) return@Runnable
                try {
                    continuation.resume(block())
                } catch (error: Throwable) {
                    continuation.resumeWithException(error)
                }
            },
        ) as Boolean
        if (!accepted && continuation.isActive) {
            continuation.resumeWithException(IllegalStateException("Android main thread rejected WebView work"))
        }
    }

    private fun decodeJsValue(value: String?): String? {
        if (value == null || value == "null") return null
        return JSONTokener(value).nextValue() as? String ?: value
    }

    private companion object {
        fun findAndroidContext(context: MangaLoaderContext): Any? {
            val androidContextClass = try {
                Class.forName("android.content.Context", false, context.javaClass.classLoader)
            } catch (_: ClassNotFoundException) {
                return null
            }
            var currentClass: Class<*>? = context.javaClass
            while (currentClass != null) {
                val field = currentClass.declaredFields.firstOrNull {
                    androidContextClass.isAssignableFrom(it.type)
                }
                if (field != null) {
                    field.isAccessible = true
                    return field.get(context)
                }
                currentClass = currentClass.superclass
            }
            return null
        }

        fun createMainThreadHandler(classLoader: ClassLoader): Any {
            val looperClass = Class.forName("android.os.Looper", false, classLoader)
            val mainLooper = looperClass.getMethod("getMainLooper").invoke(null)
            val handlerClass = Class.forName("android.os.Handler", false, classLoader)
            return handlerClass.getConstructor(looperClass).newInstance(mainLooper)
        }
    }
}
