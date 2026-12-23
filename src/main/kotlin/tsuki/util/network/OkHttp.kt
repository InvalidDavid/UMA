package tsuki.util.network

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val DEFAULT_CACHE_CONTROL: CacheControl =
    CacheControl.Builder().maxAge(10, TimeUnit.MINUTES).build()

class HttpStatusException(
    val statusCode: Int,
) : IOException("HTTP request failed with status $statusCode")

suspend fun OkHttpClient.get(
    url: String,
    headers: Headers = Headers.Builder().build(),
    fetch: Fetch? = null,
    cacheControl: CacheControl = DEFAULT_CACHE_CONTROL,
    ensureSuccess: Boolean = true,
): Response = get(url.toHttpUrl(), headers, fetch, cacheControl, ensureSuccess)

suspend fun OkHttpClient.get(
    url: HttpUrl,
    headers: Headers = Headers.Builder().build(),
    fetch: Fetch? = null,
    cacheControl: CacheControl = DEFAULT_CACHE_CONTROL,
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .cacheControl(cacheControl)
        .apply { fetch?.let { this.fetch(it) } }
        .get()
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.post(
    url: String,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    fetch: Fetch? = null,
    ensureSuccess: Boolean = true,
): Response = post(url.toHttpUrl(), body, headers, fetch, ensureSuccess)

suspend fun OkHttpClient.post(
    url: HttpUrl,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    fetch: Fetch? = null,
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .post(body)
        .apply { fetch?.let { this.fetch(it) } }
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.put(
    url: String,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = put(url.toHttpUrl(), body, headers, ensureSuccess)

suspend fun OkHttpClient.put(
    url: HttpUrl,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .put(body)
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.patch(
    url: String,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = patch(url.toHttpUrl(), body, headers, ensureSuccess)

suspend fun OkHttpClient.patch(
    url: HttpUrl,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .patch(body)
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.delete(
    url: String,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = delete(url.toHttpUrl(), headers, ensureSuccess)

suspend fun OkHttpClient.delete(
    url: HttpUrl,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .delete()
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.delete(
    url: String,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = delete(url.toHttpUrl(), body, headers, ensureSuccess)

suspend fun OkHttpClient.delete(
    url: HttpUrl,
    body: RequestBody,
    headers: Headers = Headers.Builder().build(),
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .delete(body)
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.head(
    url: String,
    headers: Headers = Headers.Builder().build(),
    cacheControl: CacheControl = DEFAULT_CACHE_CONTROL,
    ensureSuccess: Boolean = true,
): Response = head(url.toHttpUrl(), headers, cacheControl, ensureSuccess)

suspend fun OkHttpClient.head(
    url: HttpUrl,
    headers: Headers = Headers.Builder().build(),
    cacheControl: CacheControl = DEFAULT_CACHE_CONTROL,
    ensureSuccess: Boolean = true,
): Response = call(
    Request.Builder()
        .url(url)
        .headers(headers)
        .cacheControl(cacheControl)
        .head()
        .build(),
    ensureSuccess,
)

suspend fun OkHttpClient.call(
    request: Request,
    ensureSuccess: Boolean = true,
): Response {
    val callStack = Exception().stackTrace
    val response = newCall(request).await(callStack)
    if (ensureSuccess && !response.isSuccessful) {
        response.close()
        throw HttpStatusException(response.code).apply { stackTrace = callStack }
    }
    return response
}

private suspend fun Call.await(callStack: Array<StackTraceElement>): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (!continuation.isCancelled) {
                        continuation.resumeWithException(
                            IOException(error.message, error).apply { stackTrace = callStack },
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, value, _ -> value.close() }
                }
            },
        )
    }
