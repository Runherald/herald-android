package com.herald.sdk.internal

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Play install referrer, through the Install Referrer library only when the app includes it (compileOnly here). */
internal object InstallReferrer {
    /** Blocks up to 10 s; call off the main thread. Null without the library, on any error, or when Play has none. */
    fun read(context: Context): String? {
        try {
            Class.forName("com.android.installreferrer.api.InstallReferrerClient")
        } catch (e: Throwable) {
            return null
        }
        return try {
            PlayReferrer.read(context)
        } catch (e: Throwable) {
            HeraldLog.info("Install referrer unavailable (${e.javaClass.simpleName})")
            null
        }
    }
}

/** Kept apart so its library classes load only after [InstallReferrer] found them. */
private object PlayReferrer {
    fun read(context: Context): String? {
        val client = InstallReferrerClient.newBuilder(context).build()
        val done = CountDownLatch(1)
        var referrer: String? = null
        client.startConnection(object : InstallReferrerStateListener {
            override fun onInstallReferrerSetupFinished(responseCode: Int) {
                if (responseCode == InstallReferrerClient.InstallReferrerResponse.OK) {
                    referrer = runCatching { client.installReferrer.installReferrer }.getOrNull()
                }
                done.countDown()
            }

            override fun onInstallReferrerServiceDisconnected() {
                done.countDown()
            }
        })
        done.await(10, TimeUnit.SECONDS)
        runCatching { client.endConnection() }
        return referrer?.takeIf { it.isNotEmpty() }
    }
}
