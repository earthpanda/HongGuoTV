package com.example.appupdater

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException

internal suspend fun <T> firstSuccessful(attempts: List<suspend () -> T>): T = coroutineScope {
    require(attempts.isNotEmpty())
    val results = Channel<Result<T>>(attempts.size)
    val jobs = attempts.map { attempt ->
        launch {
            try { results.send(Result.success(attempt())) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { results.send(Result.failure(error)) }
        }
    }
    try {
        var lastError: Throwable? = null
        repeat(attempts.size) {
            val result = results.receive()
            if (result.isSuccess) return@coroutineScope result.getOrThrow()
            lastError = result.exceptionOrNull()
        }
        throw IOException("无法获取更新信息", lastError)
    } finally {
        jobs.forEach { it.cancel() }
        results.close()
    }
}
