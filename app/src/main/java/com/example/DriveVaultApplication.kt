package com.example

import android.app.Application
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.request.CachePolicy
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import java.io.File
import java.io.IOException

/**
 * Configures DriveVault's runtime privacy boundary:
 * - Zero disk caching for SSD image previews (strictly volatile RAM-only).
 * - Hard-blocked offline HTTP Call.Factory so Coil can never initiate any network socket.
 * - Proactively purges any residual cache directories on startup.
 */
class DriveVaultApplication : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        purgeInternalCacheSafely()
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .diskCache(null)
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .respectCacheHeaders(false)
            .callFactory(OfflineBlockingCallFactory)
            .build()
    }

    fun clearVolatileMediaAndCache() {
        runCatching {
            Coil.imageLoader(this).memoryCache?.clear()
        }
        purgeInternalCacheSafely()
    }

    private fun purgeInternalCacheSafely() {
        runCatching {
            val imageCacheDir = File(cacheDir, "image_cache")
            if (imageCacheDir.exists()) {
                imageCacheDir.deleteRecursively()
            }
        }
    }

    companion object {
        internal val OfflineBlockingCallFactory: Call.Factory = Call.Factory { request ->
            OfflineBlockedCall(request)
        }
    }
}

private class OfflineBlockedCall(private val originalRequest: Request) : Call {
    @Volatile
    private var cancelled = false

    override fun request(): Request = originalRequest

    override fun execute(): Response {
        throw IOException("Network access is strictly disabled in DriveVault (offline-only mode).")
    }

    override fun enqueue(responseCallback: Callback) {
        responseCallback.onFailure(
            this,
            IOException("Network access is strictly disabled in DriveVault (offline-only mode).")
        )
    }

    override fun cancel() {
        cancelled = true
    }

    override fun isExecuted(): Boolean = false

    override fun isCanceled(): Boolean = cancelled

    override fun timeout(): Timeout = Timeout.NONE

    override fun clone(): Call = OfflineBlockedCall(originalRequest)
}
