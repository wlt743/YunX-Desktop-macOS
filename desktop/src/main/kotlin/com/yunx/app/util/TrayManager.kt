package com.yunx.app.util

import com.yunx.app.AppContext
import java.awt.EventQueue
import java.awt.Image
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * 系统托盘管理器。
 *
 * 右键菜单用 JNA 调 Win32 TrackPopupMenu（CreatePopupMenu + AppendMenuW），
 * 中文正常、暗色跟随系统。不用 Swing、不自绘窗口。
 */
object TrayManager {

    private const val TAG = "YunX-Tray"

    private var trayIcon: TrayIcon? = null
    private var macTrayProc: Process? = null

    /** 是否已安装托盘图标 */
    val isInstalled: Boolean
        get() = trayIcon != null || macTrayProc?.isAlive == true

    /**
     * 安装托盘图标。
     * @param image 图标
     * @param onLeftClick 左键单击回调
     * @param onRightClick 右键单击回调（屏幕坐标 x, y）
     */
    fun install(
        image: BufferedImage,
        onLeftClick: () -> Unit,
        onRightClick: (Int, Int) -> Unit
    ) {
        if (!SystemTray.isSupported()) return
        if (trayIcon != null) uninstall()

        val icon = TrayIcon(image.getScaledInstance(16, 16, Image.SCALE_SMOOTH), "云析 YunX-Desktop").apply {
            isImageAutoSize = true
            // 空 PopupMenu：Windows 必须设才能收到右键事件
            popupMenu = PopupMenu()
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) onLeftClick()
                }
                override fun mousePressed(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON3) {
                        e.consume()
                        onRightClick(e.xOnScreen, e.yOnScreen)
                    }
                }
            })
        }
        runCatching {
            SystemTray.getSystemTray().add(icon)
            trayIcon = icon
        }
    }

    /**
     * macOS 菜单栏图标：走独立 Swift 辅助进程（[yunx-tray-helper]），
     * 绝不能用 AWT TrayIcon —— 它在 macOS 会创建 500x500 的伴生窗口盖在主窗口上，导致整个界面点不动。
     *
     * 辅助进程的菜单项点击后向 stdout 打印 show / quit，这里读取并回调。
     */
    fun installMac(image: BufferedImage, onShow: () -> Unit, onQuit: () -> Unit) {
        if (macTrayProc?.isAlive == true) return
        val helper = extractMacTrayHelper() ?: run {
            Log.w(TAG, "macOS 托盘辅助程序缺失（yunx/yunx-tray-helper 资源未打包），跳过菜单栏图标")
            return
        }
        val iconFile = File(AppContext.cacheDir, "tray-icon.png")
        runCatching {
            iconFile.parentFile?.mkdirs()
            ImageIO.write(image, "png", iconFile)
        }.onFailure { Log.w(TAG, "写托盘图标失败: ${it.message}") }
        runCatching {
            val p = ProcessBuilder(helper.absolutePath, iconFile.absolutePath)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            macTrayProc = p
            Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        when (line.trim()) {
                            "show" -> EventQueue.invokeLater { onShow() }
                            "quit" -> EventQueue.invokeLater { onQuit() }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "yunx-mac-tray-reader"
            }.start()
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { p.destroy() } })
            Log.i(TAG, "macOS 菜单栏图标已启动")
        }.onFailure { Log.w(TAG, "启动 macOS 托盘辅助进程失败: ${it.message}") }
    }

    /** 从 jar 资源释放 Swift 辅助程序到缓存目录（原子替换，可执行位） */
    private fun extractMacTrayHelper(): File? = runCatching {
        val out = File(AppContext.cacheDir, "tools/yunx-tray-helper")
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "yunx-tray-helper.tmp")
        val stream = javaClass.classLoader.getResourceAsStream("yunx/yunx-tray-helper") ?: return null
        stream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        tmp.setExecutable(true)
        if (!tmp.renameTo(out)) {
            out.delete()
            tmp.renameTo(out)
        }
        out.takeIf { it.isFile && it.canExecute() } ?: out.also { it.setExecutable(true) }
    }.getOrNull()

    /** 移除托盘图标 */
    fun uninstall() {
        trayIcon?.let { icon ->
            runCatching { SystemTray.getSystemTray().remove(icon) }
            trayIcon = null
        }
    }

    /**
     * 显示系统通知。
     *
     * 走 AWT 托盘图标的原生气泡（Windows 10/11 会归入通知中心）。
     * 注意：托盘图标必须处于可见状态，否则 Windows 不会显示。
     * 这里不能用 Compose 的 TrayState —— 托盘图标已改为手写 AWT TrayIcon，没有 TrayState 实例。
     */
    fun showNotification(title: String, message: String) {
        val icon = trayIcon ?: return
        runCatching { icon.displayMessage(title, message, TrayIcon.MessageType.NONE) }
            .onFailure { Log.w("YunX-Tray", "showNotification failed: ${it.message}") }
    }

    /** 从 classpath 加载 icon.png */
    fun loadTrayIcon(): BufferedImage? = runCatching {
        val stream = Thread.currentThread().contextClassLoader
            ?.getResourceAsStream("icon.png") ?: return@runCatching null
        ImageIO.read(stream)
    }.getOrNull()
}
