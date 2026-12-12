package com.kreativekoala.echonote.measurement

import android.app.Application
import android.content.Context
import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import com.kreativekoala.echonote.service.Funnel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Switch and wiring for the per-language funnel (docs/language-funnel.md). Everything it adds is off unless BOTH hold:
 * the build has a flag address (`clearvoice.funnelFlagUrl` in local.properties, blank by default, never committed) and the
 * file at that address says `"language_funnel": true`.
 *
 * With no address, [init] returns at once: no thread, no coroutine, no network, no stored value. With an address and the
 * flag false, the only things that happen are one small GET of the flag file (at most every 12 hours, nothing identifying
 * is sent with it) and storing the answer in this object's own SharedPreferences file.
 */
object LanguageFunnel : FunnelGate {
    const val FLAG = "language_funnel"
    private const val PREFS = "language_funnel_v1"

    @Volatile private var enabled = false
    @Volatile private var trLang: String? = null
    @Volatile private var started = false

    override fun on() = enabled
    override fun uiLanguage() = FunnelLabels.uiLanguage(Locale.getDefault())
    override fun transcriptionLanguage() = trLang

    /** Call once from Application.onCreate, after [Funnel.init]. Does no work on the calling thread. */
    fun init(app: Application, flagUrl: String, languages: Flow<TranscriptionLanguage>, scope: CoroutineScope) {
        try {
            if (flagUrl.isBlank() || started) return
            started = true
            Executors.newSingleThreadExecutor { r -> Thread(r, "language-funnel").apply { isDaemon = true } }.execute {
                try { run(app, flagUrl.trim(), languages, scope) } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
    }

    private fun run(app: Application, flagUrl: String, languages: Flow<TranscriptionLanguage>, scope: CoroutineScope) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val flags = AppFlags(
            store = object : KeyValueStore {
                override fun getString(key: String) = prefs.getString(key, null)
                override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
            },
            fetch = { fetch(flagUrl) },
            nowMs = System::currentTimeMillis,
            keys = listOf(FLAG, InstallReferrerParser.FLAG, com.kreativekoala.echonote.lifecycle.LifecycleGate.FLAG)
        )
        flags.refreshIfStale()
        // The same file also carries the switch of the optional usage information (lifecycle/): no second request.
        com.kreativekoala.echonote.lifecycle.LifecycleReporter.onFlagsRefreshed()
        if (!flags.cached(FLAG)) return
        enabled = true
        val installedAt = try { app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime } catch (_: Throwable) { 0L }
        if (InstallAge.eligible(installedAt, System.currentTimeMillis())) Funnel.firstLaunch()
        Funnel.languageProperties()
        if (referrerWanted(flags)) {
            ReferrerCollector(
                store = object : KeyValueStore {
                    override fun getString(key: String) = prefs.getString(key, null)
                    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
                },
                source = { PlayReferrerSource(app) },
                report = { src, cmp -> Funnel.installReferrer(src, cmp) }
            ).run(installedAt, System.currentTimeMillis())
        }
        scope.launch {
            try {
                languages.collect {
                    trLang = FunnelLabels.transcriptionLanguage(it)
                    Funnel.languageProperties()
                }
            } catch (_: Throwable) { }
        }
    }

    private fun readUpTo(input: java.io.InputStream, max: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (out.size() < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    /** The install referrer is only read when BOTH switches are on: its labels travel as events of the language funnel. */
    fun referrerWanted(flags: AppFlags): Boolean = flags.cached(FLAG) && flags.cached(InstallReferrerParser.FLAG)

    /** The flag file as text, or null. https only, no redirects, no cookies, 4 KB at most; nothing about the user or the phone is sent. */
    private fun fetch(address: String): String? {
        val url = URL(address)
        if (!url.protocol.equals("https", ignoreCase = true)) return null
        val c = url.openConnection() as HttpURLConnection
        return try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 5_000
            c.readTimeout = 5_000
            c.useCaches = false
            if (c.responseCode != 200) null else c.inputStream.use { readUpTo(it, 4096) }
        } finally {
            c.disconnect()
        }
    }
}
