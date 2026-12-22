package com.yunx.app.ui.jcef

import com.yunx.app.AppContext
import com.yunx.app.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONArray
import java.io.File
import java.util.Base64

/**
 * macOS 登录窗口控制器：拉起 Swift WKWebView（Safari / WebKit 内核）辅助进程加载登录页。
 *
 * - 辅助进程是独立 NSWindow，用户在里面登录；
 * - 辅助进程每 0.8s 通过 WKHTTPCookieStore 读取全量 Cookie（含 HttpOnly），
 *   所以 __pus / __puus 这类脚本读不到的 Cookie 也能拿到；
 * - 这里按 domains 过滤域名、拼成 Cookie 头，通过 [cookies] 暴露给登录页自动检测。
 */
class MacWebLogin(
    private val loginUrl: String,
    private val domains: List<String>,
    private val title: String
) {
    private companion object {
        const val TAG = "YunX-MacLogin"
    }

    private val _cookies = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 8)
    val cookies: SharedFlow<String> = _cookies

    private var proc: Process? = null
    @Volatile
    private var lastCookieHeader: String = ""

    /** 打开窗口；已有进程时发 focus 把它提到前台。返回是否成功 */
    @Synchronized
    fun start(): Boolean {
        val existing = proc
        if (existing?.isAlive == true) {
            runCatching {
                existing.outputStream.write("focus\n".toByteArray(Charsets.UTF_8))
                existing.outputStream.flush()
            }
            return true
        }
        val helper = extractHelper() ?: run {
            Log.w(TAG, "登录窗口辅助程序缺失（yunx/yunx-login-helper 资源未打包）")
            return false
        }
        return runCatching {
            val p = ProcessBuilder(helper.absolutePath, loginUrl, title)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            proc = p
            lastCookieHeader = ""
            Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        when {
                            line.startsWith("cookies\t") -> handleCookies(line.removePrefix("cookies\t"))
                            line.startsWith("error\t") ->
                                Log.w(TAG, "登录窗口: ${line.removePrefix("error\t")}")
                            line.startsWith("loaded\t") ->
                                Log.i(TAG, "登录窗口已加载: ${line.removePrefix("loaded\t")}")
                            line == "closed" -> Log.i(TAG, "登录窗口已关闭")
                        }
                    }
                }
                Log.i(TAG, "登录窗口进程结束 exit=${runCatching { p.exitValue() }.getOrNull()}")
            }.apply {
                isDaemon = true
                name = "yunx-mac-login-reader"
            }.start()
            true
        }.onFailure { Log.w(TAG, "启动登录窗口失败: ${it.message}") }.getOrDefault(false)
    }

    /** 关闭登录窗口（退出登录页时调用） */
    @Synchronized
    fun close() {
        runCatching {
            proc?.outputStream?.write("close\n".toByteArray(Charsets.UTF_8))
            proc?.outputStream?.flush()
        }
        val p = proc
        proc = null
        if (p != null) {
            // 给它一点时间自行关闭，避免残留进程
            Thread {
                runCatching { if (!p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) p.destroy() }
            }.apply {
                isDaemon = true
                name = "yunx-mac-login-closer"
            }.start()
        }
    }

    /** 辅助进程是否还在跑（窗口是否还开着） */
    fun isAlive(): Boolean = proc?.isAlive == true

    private fun handleCookies(b64: String) {
        val header = runCatching {
            val json = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
            val arr = JSONArray(json)
            buildCookieHeader(arr)
        }.getOrNull()
        if (header.isNullOrEmpty()) return
        if (header != lastCookieHeader) {
            lastCookieHeader = header
            _cookies.tryEmit(header)
        }
    }

    private fun buildCookieHeader(arr: JSONArray): String {
        val suffixes = domains.map { it.trim().removePrefix(".").lowercase() }.filter { it.isNotEmpty() }
        val pairs = LinkedHashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val domain = o.optString("domain").removePrefix(".").lowercase()
            val matched = suffixes.isEmpty() || suffixes.any { s ->
                domain == s || domain.endsWith(".$s") || s.endsWith(".$domain")
            }
            if (!matched) continue
            val name = o.optString("name")
            val value = o.optString("value")
            if (name.isNotBlank()) pairs[name] = value
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun extractHelper(): File? = runCatching {
        val out = File(AppContext.cacheDir, "tools/yunx-login-helper")
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "yunx-login-helper.tmp")
        val stream = javaClass.classLoader.getResourceAsStream("yunx/yunx-login-helper") ?: return null
        stream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        tmp.setExecutable(true)
        if (!tmp.renameTo(out)) {
            out.delete()
            tmp.renameTo(out)
        }
        out.takeIf { it.isFile && it.canExecute() } ?: out.also { it.setExecutable(true) }
    }.getOrNull()
}
