package com.yunx.app.util

import com.sun.jna.platform.win32.Crypt32Util
import com.yunx.app.AppContext
import java.security.MessageDigest
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 一键从本机浏览器导入网盘登录 Cookie（方案 A）。
 *
 * - Chromium 系（Chrome / Edge / 360 / QQ / 搜狗 / Opera / Brave 等）：
 *   Network\Cookies（SQLite）中的 encrypted_value 为 "v10" 前缀 + Windows DPAPI 加密载荷，
 *   用 CryptUnprotectData 解密（同一 Windows 用户下可解）。
 *   "v20" 前缀为「应用绑定加密」（Chrome 127+ / 较新 Edge），本应用无法解密 → 跳过该 Cookie。
 * - Firefox：cookies.sqlite 中 value 为明文，直接读取。
 */
object BrowserCookieImporter {

    private const val TAG = "YunX-Cookie"

    enum class Kind { CHROMIUM, FIREFOX }

    data class BrowserInfo(
        val id: String,
        val displayName: String,
        val kind: Kind,
        val profileDirs: List<File>,
        /** macOS Keychain 里的 Safe Storage 服务名 / 账号（Chromium 系解密用） */
        val safeStorageService: String? = null,
        val safeStorageAccount: String? = null
    )

    data class FoundCookies(
        val browserName: String,
        val cookie: String,
        val count: Int
    )

    /** 平台 → 需要匹配的 Cookie 域名后缀 */
    fun domainSuffixes(platform: String): List<String> = when (platform) {
        "QUARK" -> listOf(".quark.cn")
        "UC" -> listOf(".uc.cn")
        "BAIDU" -> listOf(".baidu.com")
        "C139" -> listOf("mail.10086.cn", "yun.139.com", ".10086.cn")
        "PAN115" -> listOf(".115.com", ".115cdn.com")
        // 视频平台（VideoLoginScreen 传的是 displayName）
        "哔哩哔哩", "BILIBILI" -> listOf(".bilibili.com")
        "小红书", "XHS" -> listOf(".xiaohongshu.com")
        "抖音", "DOUYIN" -> listOf(".douyin.com")
        "快手", "KUAISHOU" -> listOf(".kuaishou.com")
        "微博", "WEIBO" -> listOf(".weibo.com")
        "AcFun", "ACFUN" -> listOf(".acfun.cn")
        "Pixiv", "PIXIV" -> listOf(".pixiv.net")
        else -> emptyList()
    }

    /** 发现本机已安装浏览器的 Cookie 库目录（存在 cookies 文件才算） */
    fun discoverBrowsers(): List<BrowserInfo> {
        if (!isWindows()) return discoverMacBrowsers()
        val local = System.getenv("LOCALAPPDATA")?.let { File(it) } ?: return emptyList()
        val roaming = System.getenv("APPDATA")?.let { File(it) } ?: return emptyList()
        val out = mutableListOf<BrowserInfo>()

        // Chromium 系：<root>/Network/Cookies
        val chromiumCandidates = listOf(
            "Chrome" to listOf(File(local, "Google\\Chrome\\User Data")),
            "Edge" to listOf(File(local, "Microsoft\\Edge\\User Data")),
            "360极速浏览器" to listOf(File(local, "360Chrome\\Chrome\\User Data")),
            "360安全浏览器" to listOf(
                File(roaming, "360se6\\User Data"),
                File(roaming, "360se\\User Data"),
                File(local, "360se6\\User Data")
            ),
            "QQ浏览器" to listOf(File(local, "Tencent\\QQBrowser\\User Data")),
            "搜狗浏览器" to listOf(
                File(roaming, "SogouExplorer\\User Data"),
                File(local, "SogouExplorer\\User Data")
            ),
            "Opera" to listOf(File(roaming, "Opera Software\\Opera Stable")),
            "Brave" to listOf(File(local, "BraveSoftware\\Brave-Browser\\User Data")),
            "Vivaldi" to listOf(File(local, "Vivaldi\\User Data"))
        )
        for ((name, roots) in chromiumCandidates) {
            val existing = roots.flatMap { chromiumProfileDirs(it) }
            if (existing.isNotEmpty()) {
                out += BrowserInfo("chromium-$name", name, Kind.CHROMIUM, existing)
            }
        }

        // Firefox：<Profiles>/xxx/cookies.sqlite
        val ffRoot = File(roaming, "Mozilla\\Firefox\\Profiles")
        if (ffRoot.isDirectory) {
            val profiles = ffRoot.listFiles { f -> f.isDirectory && File(f, "cookies.sqlite").exists() }
                ?.toList() ?: emptyList()
            if (profiles.isNotEmpty()) {
                out += BrowserInfo("firefox", "Firefox", Kind.FIREFOX, profiles)
            }
        }
        return out
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name", "").lowercase().contains("win")

    /** macOS：Chromium 系在 ~/Library/Application Support/<厂商>/...，Firefox 同结构 */
    private fun discoverMacBrowsers(): List<BrowserInfo> {
        val appSupport = File(System.getProperty("user.home"), "Library/Application Support")
        val out = mutableListOf<BrowserInfo>()
        // (显示名, Keychain 账号, Safe Storage 服务, 数据根目录)
        val chromium = listOf(
            listOf("Chrome", "Chrome", "Chrome Safe Storage", "Google/Chrome"),
            listOf("Microsoft Edge", "Microsoft Edge", "Microsoft Edge Safe Storage", "Microsoft Edge"),
            listOf("Brave", "Brave", "Brave Safe Storage", "BraveSoftware/Brave-Browser"),
            listOf("Vivaldi", "Vivaldi", "Vivaldi Safe Storage", "Vivaldi"),
            listOf("Chromium", "Chromium", "Chromium Safe Storage", "Chromium"),
            listOf("Opera", "Opera", "Opera Safe Storage", "com.operasoftware.Opera")
        )
        for ((name, account, service, rel) in chromium) {
            val root = File(appSupport, rel)
            val profiles = chromiumProfileDirs(root)
            if (profiles.isNotEmpty()) {
                out += BrowserInfo("chromium-$name", name, Kind.CHROMIUM, profiles, service, account)
            }
        }
        val ffRoot = File(appSupport, "Firefox/Profiles")
        if (ffRoot.isDirectory) {
            val profiles = ffRoot.listFiles { f -> f.isDirectory && File(f, "cookies.sqlite").exists() }
                ?.toList() ?: emptyList()
            if (profiles.isNotEmpty()) {
                out += BrowserInfo("firefox", "Firefox", Kind.FIREFOX, profiles)
            }
        }
        return out
    }

    /**
     * 在一个用户数据根目录下找所有带 Cookies 文件的 profile 目录。
     * - 根目录本身（Opera 等直接放根下）
     * - 一层子目录（Default / Profile 1 / Profile 2 ...）
     */
    private fun chromiumProfileDirs(root: File): List<File> {
        if (!root.isDirectory) return emptyList()
        val candidates = mutableListOf<File>()
        candidates += root
        root.listFiles { f -> f.isDirectory }?.let { candidates += it }
        return candidates.filter { chromiumCookiesFile(it).isFile }
    }

    /**
     * Chromium 系 Cookies 文件位置：
     * - Windows 新路径 `<profile>\Network\Cookies`，老路径 `<profile>\Cookies`；
     * - macOS / Linux `<profile>/Network/Cookies`，老路径 `<profile>/Cookies`。
     */
    private fun chromiumCookiesFile(profileDir: File): File {
        val candidates = if (isWindows()) {
            listOf(File(profileDir, "Network\\Cookies"), File(profileDir, "Cookies"))
        } else {
            listOf(File(profileDir, "Network/Cookies"), File(profileDir, "Cookies"))
        }
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    /** 从指定浏览器导入指定平台的 Cookie；未找到返回 null */
    fun importFrom(browser: BrowserInfo, domains: List<String>): FoundCookies? =
        when (browser.kind) {
            Kind.CHROMIUM -> importChromium(browser, domains)
            Kind.FIREFOX -> importFirefox(browser, domains)
        }

    // ---------- Chromium ----------

    private fun importChromium(browser: BrowserInfo, domains: List<String>): FoundCookies? {
        for (root in browser.profileDirs) {
            val cookiesFile = chromiumCookiesFile(root)
            if (!cookiesFile.exists()) continue
            val copy = File(AppContext.cacheDir, "browser-cookies-${System.nanoTime()}.db")
            try {
                cookiesFile.copyTo(copy, overwrite = true)
                val cookie = extractChromium(copy, domains, browser) ?: continue
                return FoundCookies(browser.displayName, cookie, cookie.split(';').size)
            } catch (e: Exception) {
                Log.w(TAG, "读取 ${browser.displayName} Cookie 失败: ${e.message}")
            } finally {
                runCatching { copy.delete() }
            }
        }
        return null
    }

    private fun extractChromium(dbFile: File, domains: List<String>, browser: BrowserInfo): String? {
        if (domains.isEmpty()) return null
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            val likeClause = domains.joinToString(" OR ") { "host_key LIKE ?" }
            conn.prepareStatement(
                "SELECT host_key, name, encrypted_value, value FROM cookies WHERE $likeClause"
            ).use { st ->
                domains.forEachIndexed { i, d -> st.setString(i + 1, "%$d%") }
                st.executeQuery().use { rs ->
                    val pairs = mutableListOf<String>()
                    while (rs.next()) {
                        val host = rs.getString(1) ?: ""
                        val name = rs.getString(2)
                        val value = decryptChromiumValue(rs.getBytes(3), host, browser) ?: continue
                        if (name.isNotBlank()) pairs += "$name=$value"
                    }
                    if (pairs.isEmpty()) return null
                    return pairs.joinToString("; ")
                }
            }
        }
    }

    /**
     * Chromium encrypted_value：
     * - "v10" 前缀 + DPAPI 载荷 → CryptUnprotectData 解密；
     * - "v20" 前缀（应用绑定加密，Chrome 127+）→ 返回 null（无法解密，跳过后整体提示）；
     * - 无前缀（个别旧版）→ 直接按 DPAPI 尝试。
     */
    private fun decryptChromiumValue(bytes: ByteArray, host: String, browser: BrowserInfo): String? {
        if (!isWindows()) return decryptMacChromiumValue(bytes, host, browser)
        if (bytes.size < 3) return null
        var offset = 0
        if (bytes[0] == 'v'.code.toByte() &&
            bytes[1] in '0'.code.toByte()..'9'.code.toByte() &&
            bytes[2] in '0'.code.toByte()..'9'.code.toByte()
        ) {
            // v10 / v20 等版本前缀
            val version = (bytes[1] - '0'.code.toByte()) * 10 + (bytes[2] - '0'.code.toByte())
            if (version >= 20) return null // 应用绑定加密，无法解密
            offset = 3
        }
        val payload = if (offset > 0) bytes.copyOfRange(offset, bytes.size) else bytes
        return runCatching {
            val plain = Crypt32Util.cryptUnprotectData(payload)
            String(plain, Charsets.UTF_8)
        }.getOrNull()
    }

    // ---------- macOS Chromium 解密（Keychain Safe Storage 密钥 → AES-128-CBC） ----------

    private val macKeyCache = ConcurrentHashMap<String, ByteArray>()

    private fun decryptMacChromiumValue(bytes: ByteArray, host: String, browser: BrowserInfo): String? {
        if (bytes.size < 4) return null
        val prefix = String(bytes, 0, 3, Charsets.US_ASCII)
        // macOS 上 Chromium 系始终是 v10/v11（Keychain 密钥 + AES-CBC），没有 Windows 的 DPAPI 封装
        if (prefix != "v10" && prefix != "v11") return null
        val service = browser.safeStorageService ?: return null
        val account = browser.safeStorageAccount ?: service.removeSuffix(" Safe Storage")
        val key = macKeyCache[service] ?: runCatching {
            macSafeStorageKey(service, account)?.also { macKeyCache[service] = it }
        }.getOrNull() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(ByteArray(16) { 0x20 })
            )
            val plain = cipher.doFinal(bytes, 3, bytes.size - 3)
            // Chrome 130+（cookies 库 schema 24+）会在明文前拼 SHA-256(host_key)
            val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray(Charsets.UTF_8))
            // 注意是 >= 32：value 为空时明文恰好只有 32 字节摘要，用 > 会漏剥、把摘要当值发出去
            val body = if (plain.size >= 32 && plain.copyOfRange(0, 32).contentEquals(digest)) {
                plain.copyOfRange(32, plain.size)
            } else {
                plain
            }
            val text = String(body, Charsets.UTF_8)
            // Cookie 头只能是可见 ASCII；解出二进制/非 ASCII 的值直接丢弃，否则 OkHttp 加头时会抛异常
            // 导致整个 Cookie 校验失败
            if (text.all { it == '\t' || it in '\u0020'..'\u007e' }) text else null
        }.getOrNull()
    }

    /** 从登录钥匙串取 Safe Storage 密钥并派生 Chromium 的 AES 密钥（PBKDF2-SHA1, 1003 轮, 16 字节） */
    private fun macSafeStorageKey(service: String, account: String): ByteArray? {
        val p = ProcessBuilder(
            "security", "find-generic-password", "-w", "-s", service, "-a", account
        ).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor() != 0 || out.isEmpty()) return null
        val spec = PBEKeySpec(out.toCharArray(), "saltysalt".toByteArray(Charsets.UTF_8), 1003, 128)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
    }

    // ---------- Firefox ----------

    private fun importFirefox(browser: BrowserInfo, domains: List<String>): FoundCookies? {
        for (profile in browser.profileDirs) {
            val dbFile = File(profile, "cookies.sqlite")
            if (!dbFile.exists()) continue
            val copy = File(AppContext.cacheDir, "ff-cookies-${System.nanoTime()}.db")
            try {
                dbFile.copyTo(copy, overwrite = true)
                val cookie = extractFirefox(copy, domains) ?: continue
                return FoundCookies(browser.displayName, cookie, cookie.split(';').size)
            } catch (e: Exception) {
                Log.w(TAG, "读取 Firefox Cookie 失败: ${e.message}")
            } finally {
                runCatching { copy.delete() }
            }
        }
        return null
    }

    private fun extractFirefox(dbFile: File, domains: List<String>): String? {
        if (domains.isEmpty()) return null
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            val likeClause = domains.joinToString(" OR ") { "host LIKE ?" }
            conn.prepareStatement(
                "SELECT host, name, value FROM moz_cookies WHERE $likeClause"
            ).use { st ->
                domains.forEachIndexed { i, d -> st.setString(i + 1, "%$d%") }
                st.executeQuery().use { rs ->
                    val pairs = mutableListOf<String>()
                    while (rs.next()) {
                        val name = rs.getString(2)
                        val value = rs.getString(3)
                        if (name.isNotBlank()) pairs += "$name=$value"
                    }
                    if (pairs.isEmpty()) return null
                    return pairs.joinToString("; ")
                }
            }
        }
    }
}
