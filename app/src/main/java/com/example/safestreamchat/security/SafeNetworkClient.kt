package com.example.safestreamchat.security

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object SafeNetworkClient {

    private val youtubeWebHost = listOf("www", "youtube", "com").joinToString(".")
    private val twitchIrcHost = "irc-ws.chat.twitch.tv"
    private val allowedHosts = setOf(youtubeWebHost, twitchIrcHost)
    private val allowedYoutubePaths = setOf(
        "/watch",
        "/live_chat",
        "/youtubei/v1/live_chat/get_live_chat"
    )

    @Volatile
    var requireActiveVpn: Boolean = false

    @Volatile
    private var appContext: Context? = null

    private val sharedPool = ConnectionPool(5, 30, TimeUnit.SECONDS)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun isVpnConnected(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
    private val resilientDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                Dns.SYSTEM.lookup(hostname)
            } catch (_: UnknownHostException) {
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                }
                Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    private val strictTlsSpec = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
        .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        .build()

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .dns(resilientDns)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(listOf(strictTlsSpec))
            .followRedirects(false)
            .followSslRedirects(false)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val host = request.url.host.lowercase()
                val path = request.url.encodedPath

                if (request.url.scheme != "https" || host !in allowedHosts) {
                    throw SecurityException("Заблокирован неразрешённый хост: $host")
                }

                if (host == youtubeWebHost && path !in allowedYoutubePaths) {
                    throw SecurityException("Заблокирован неразрешённый путь: $path")
                }

                if (requireActiveVpn && !isVpnConnected()) {
                    throw IOException("VPN отключён — трафик заблокирован")
                }

                try {
                    chain.proceed(request)
                } catch (e: IOException) {
                    sharedPool.evictAll()
                    throw e
                }
            }
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.headers.byteCount() > 32_768L) {
                    response.close()
                    throw SecurityException("Превышен допустимый размер HTTP-заголовков")
                }
                response
            }
            .build()
    }

    fun cancelAllActiveConnections() {
        Thread {
            try {
                client.dispatcher.cancelAll()
                sharedPool.evictAll()
            } catch (_: Exception) {
            }
        }.start()
    }
}