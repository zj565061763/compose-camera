package com.sd.lib.compose.camera

import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor

internal inline fun <T> ListenableFuture<T>.addCallback(
  executor: Executor,
  crossinline onResult: (Result<T>) -> Unit,
) {
  addListener(
    {
      val result = try {
        Result.success(get())
      } catch (error: ExecutionException) {
        Result.failure(error.cause ?: error)
      } catch (error: Exception) {
        Result.failure(error)
      }
      onResult(result)
    },
    executor,
  )
}
