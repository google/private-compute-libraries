/*
 * Copyright 2022 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.libraries.pcc.chronicle.api.remote

import android.os.RemoteException
import android.os.TransactionTooLargeException
import com.google.android.libraries.pcc.chronicle.api.error.PolicyViolation
import com.google.android.libraries.pcc.chronicle.util.Logcat
import kotlinx.coroutines.CoroutineExceptionHandler

private val logcat = Logcat.serverSide

/**
 * Creates a [CoroutineExceptionHandler] from the receiving [IResponseCallback].
 *
 * This [CoroutineExceptionHandler] can be used in conjunction with a SupervisorJob-based coroutine
 * scope to unlock the following functionality:
 * * Not crashing the server application if an exception is thrown while handling a request.
 * * Reporting that exception back to the client application via [IResponseCallback.onError].
 *
 * Before reporting the error to the client application, the handler will first ping the binder for
 * the [IResponseCallback] to skip dead clients. If delivering the error throws a
 * [TransactionTooLargeException], the handler logs a warning and retries with a small bounded
 * fallback [RemoteError] preserving the original error type so live clients fail fast. Any other
 * [RemoteException] (such as a [android.os.DeadObjectException] if the client dies concurrently, or
 * a failure delivering the fallback error) is caught and logged rather than crashing the server
 * process.
 *
 * **Note:** This method is intended for use by internal Chronicle infrastructure, it should not be
 * necessary to be used by clients of Chronicle directly.
 */
fun IResponseCallback.createCoroutineExceptionHandler(): CoroutineExceptionHandler =
  CoroutineExceptionHandler { _, throwable ->
    if (!asBinder().pingBinder()) return@CoroutineExceptionHandler

    val remoteError =
      when (throwable) {
        is RemoteError -> throwable
        is PolicyViolation ->
          RemoteError(
            type = RemoteErrorMetadata.Type.POLICY_VIOLATION,
            message = throwable.toString(),
          )
        else ->
          RemoteError(
            type = RemoteErrorMetadata.Type.UNKNOWN,
            message = "Unknown error occurred: ${throwable.javaClass}",
          )
      }

    // If the binder is alive, send the error.
    try {
      onError(remoteError)
    } catch (e: TransactionTooLargeException) {
      logcat.w(
        e,
        "Error payload too large for IResponseCallback.onError; sending bounded fallback error",
      )
      try {
        onError(
          RemoteError(
            remoteErrorMetadata {
              errorTypeValue = remoteError.metadata.errorTypeValue
              message =
                "Error payload too large to transmit (${remoteError.metadata.errorType.name})."
            }
          )
        )
      } catch (fallbackException: RemoteException) {
        logcat.w(
          fallbackException,
          "Failed to report fallback error to client via IResponseCallback.onError",
        )
      }
    } catch (e: RemoteException) {
      logcat.w(e, "Failed to report error to client via IResponseCallback.onError")
    }
  }
