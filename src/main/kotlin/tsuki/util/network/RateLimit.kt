package tsuki.util.network

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Limits matching requests with a sliding window and optional minimum spacing between dispatches.
 *
 * Multiple calls add rules to the same builder; the first matching [shouldLimit] predicate governs a request.
 */
fun OkHttpClient.Builder.rateLimit(
    permits: Int,
    period: Duration = 1.seconds,
    interval: Duration = Duration.ZERO,
    shouldLimit: (HttpUrl) -> Boolean = { true },
): OkHttpClient.Builder = apply {
    require(permits > 0) { "permits must be positive" }
    require(period > Duration.ZERO) { "period must be positive" }
    require(interval >= Duration.ZERO) { "interval cannot be negative" }

    val rule = RateLimitRule(permits, period.inWholeNanoseconds, interval.inWholeNanoseconds, shouldLimit)
    val existing = networkInterceptors().filterIsInstance<RateLimitInterceptor>().firstOrNull()
    if (existing != null) {
        existing.addRule(rule)
    } else {
        if (interceptors().none { it === RateLimitTaggingInterceptor }) {
            addInterceptor(RateLimitTaggingInterceptor)
        }
        addNetworkInterceptor(RateLimitInterceptor(rule))
    }
}

private data class RateLimitRule(
    val permits: Int,
    val periodNanos: Long,
    val intervalNanos: Long,
    val shouldLimit: (HttpUrl) -> Boolean,
)

private class RateLimitState {
    var applied = false
}

private object RateLimitTaggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .tag(RateLimitState::class.java, RateLimitState())
            .build()
        return chain.proceed(request)
    }
}

private class RateLimitInterceptor(rule: RateLimitRule) : Interceptor {
    private class Limiter(val rule: RateLimitRule) {
        val dispatches = ArrayDeque<Long>(rule.permits)
        val lock = ReentrantLock(true)
        val condition = lock.newCondition()
        var lastDispatch = Long.MIN_VALUE
    }

    private val limiters = mutableListOf(Limiter(rule))

    fun addRule(rule: RateLimitRule) {
        limiters += Limiter(rule)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = chain.call()
        val request = chain.request()
        val limiter = limiters.firstOrNull { it.rule.shouldLimit(request.url) }
            ?: return chain.proceed(request)
        val state = request.tag(RateLimitState::class.java)
        if (state?.applied == true) return chain.proceed(request)

        limiter.acquire(call)
        state?.applied = true
        return chain.proceed(request)
    }

    private fun Limiter.acquire(call: Call) = lock.withLock {
        while (true) {
            if (call.isCanceled()) throw IOException("Canceled")
            val now = System.nanoTime()
            while (dispatches.isNotEmpty() && now - dispatches.first() >= rule.periodNanos) {
                dispatches.removeFirst()
            }

            val windowWait = if (dispatches.size < rule.permits) {
                0L
            } else {
                rule.periodNanos - (now - dispatches.first())
            }
            val intervalWait = if (lastDispatch == Long.MIN_VALUE) {
                0L
            } else {
                rule.intervalNanos - (now - lastDispatch)
            }
            val wait = maxOf(windowWait, intervalWait, 0L)
            if (wait == 0L) {
                val dispatchedAt = System.nanoTime()
                dispatches.addLast(dispatchedAt)
                lastDispatch = dispatchedAt
                return@withLock
            }

            try {
                condition.awaitNanos(minOf(wait, CANCELLATION_CHECK_NANOS))
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for rate limit", error)
            }
        }
    }

    private companion object {
        const val CANCELLATION_CHECK_NANOS = 100_000_000L
    }
}
