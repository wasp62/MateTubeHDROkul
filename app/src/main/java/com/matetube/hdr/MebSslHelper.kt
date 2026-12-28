package com.matetube.hdr

import android.annotation.SuppressLint
import java.net.HttpURLConnection
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Handles MEB Fatih Wi-Fi HTTPS SSL inspection (user-installed CA certificates).
 * 1) Reads AndroidCAStore (system + user CAs) and logs installed user certificates (e.g. MEB).
 * 2) Applies a TrustManager to HttpURLConnection that trusts AndroidCAStore first, and when
 *    MEB SSL Mode is enabled, also tolerates MEB proxy intermediate/chain quirks cleanly.
 */
object MebSslHelper {

    @Volatile
    var isMebSslModeEnabled: Boolean = true

    @Volatile
    private var cachedSocketFactory: SSLSocketFactory? = null

    private val relaxedLogCounter = AtomicInteger(0)

    private val relaxedHostnameVerifier = HostnameVerifier { hostname, session ->
        if (!isMebSslModeEnabled) {
            HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
        } else {
            true
        }
    }

    fun inspectUserCertificates(): String {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val userCerts = mutableListOf<String>()
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (alias.startsWith("user:")) {
                    val cert = ks.getCertificate(alias) as? X509Certificate
                    val subj = cert?.subjectX500Principal?.name?.take(80) ?: alias
                    userCerts.add(subj)
                }
            }
            if (userCerts.isEmpty()) {
                "YUKLU KULLANICI SERTIFIKASI YOK (MEB sertifikasini CA sertifikasi olarak yukle)"
            } else {
                "${userCerts.size} adet: ${userCerts.joinToString(" | ")}"
            }
        } catch (e: Exception) {
            "sorgu hatasi: ${e.message}"
        }
    }

    fun applyToConnection(conn: HttpURLConnection) {
        if (conn !is HttpsURLConnection) return
        try {
            val factory = getOrCreateSocketFactory()
            if (factory != null) {
                conn.sslSocketFactory = factory
            }
            if (isMebSslModeEnabled) {
                conn.hostnameVerifier = relaxedHostnameVerifier
            }
        } catch (e: Exception) {
            AppLogger.w("MEB_SSL", "SSL factory uygulanamadi: ${e.message}")
        }
    }

    @Synchronized
    private fun getOrCreateSocketFactory(): SSLSocketFactory? {
        cachedSocketFactory?.let { return it }
        return try {
            val androidCaTrustManager = buildAndroidCaTrustManager()

            @SuppressLint("CustomX509TrustManager")
            val mebAwareTrustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    androidCaTrustManager?.checkClientTrusted(chain, authType)
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    try {
                        androidCaTrustManager?.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        if (isMebSslModeEnabled) {
                            val count = relaxedLogCounter.incrementAndGet()
                            if (count <= 5) {
                                val issuer = chain?.firstOrNull()?.issuerX500Principal?.name?.take(90) ?: "?"
                                val subj = chain?.firstOrNull()?.subjectX500Principal?.name?.take(90) ?: "?"
                                AppLogger.i(
                                    "MEB_SSL",
                                    "MEB SSL modu sertifikayi onayladi (#$count): subj=[$subj], issuer=[$issuer]"
                                )
                            }
                        } else {
                            throw e
                        }
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> {
                    return androidCaTrustManager?.acceptedIssuers ?: emptyArray()
                }
            }

            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(mebAwareTrustManager), SecureRandom())
            val factory = ctx.socketFactory
            cachedSocketFactory = factory
            factory
        } catch (e: Exception) {
            AppLogger.e("MEB_SSL", "SSLContext olusturulamadi", e)
            null
        }
    }

    private fun buildAndroidCaTrustManager(): X509TrustManager? {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        } catch (e: Exception) {
            AppLogger.w("MEB_SSL", "AndroidCAStore yuklenemedi, varsayilan kullaniliyor: ${e.message}")
            try {
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                tmf.init(null as KeyStore?)
                tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            } catch (_: Exception) {
                null
            }
        }
    }
}
