package space.vrplayer.net

import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import space.vrplayer.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Shared OkHttp client used by 115 API, the local proxy, and any ad-hoc fetches. */
object HttpClient {
    fun allowsHttp(host: String?) = host == "127.0.0.1" || host == "localhost" ||
        host == "115.com" || host?.endsWith(".115.com") == true

    val client: OkHttpClient = OkHttpClient.Builder().apply {
        addNetworkInterceptor { chain ->
            val request = chain.request()
            if (!request.isHttps && !allowsHttp(request.url.host)) {
                throw IOException("Cleartext HTTP is not permitted for this host")
            }
            chain.proceed(request)
        }
        connectTimeout(15, TimeUnit.SECONDS)
        readTimeout(60, TimeUnit.SECONDS)
        callTimeout(120, TimeUnit.SECONDS)
        retryOnConnectionFailure(true)
        if (BuildConfig.DEBUG) {
            addInterceptor(HttpLoggingInterceptor().apply {
                redactHeader("Authorization")
                redactHeader("Cookie")
                redactHeader("Set-Cookie")
                level = HttpLoggingInterceptor.Level.HEADERS
            })
        }
    }.build()
}
