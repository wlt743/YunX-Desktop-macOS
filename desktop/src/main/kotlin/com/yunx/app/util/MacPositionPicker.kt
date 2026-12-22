package com.yunx.app.util

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Cursor
import java.awt.EventQueue
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Area
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.CountDownLatch
import javax.swing.JPanel
import javax.swing.JWindow

/**
 * macOS 版「主窗口位置」遮罩选位器。
 *
 * 与 Windows 的 C# 遮罩（[PositionPicker]）行为一致：全屏半透明遮罩、中间一个代表主窗口的框，
 * 拖动框到目标位置，回车/双击确认，Esc 取消。返回 AWT 屏幕坐标（macOS 上即逻辑点）。
 *
 * 实现走 Swing 无边框 JWindow + 逐像素透明（macOS 支持 PERPIXEL_TRANSLUCENT），
 * 因此遮罩透明区域背后是实时桌面，不是截图。
 */
internal object MacPositionPicker {

    fun pick(
        boxWidth: Int,
        boxHeight: Int,
        initialX: Int,
        initialY: Int,
        colorRgb: Int
    ): PositionPicker.Position? {
        val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
        var virtual = Rectangle()
        ge.screenDevices.forEach { dev ->
            runCatching { virtual = virtual.union(dev.defaultConfiguration.bounds) }
        }
        if (virtual.isEmpty) return null

        val latch = CountDownLatch(1)
        var result: PositionPicker.Position? = null

        EventQueue.invokeLater {
            try {
                val box = Rectangle(
                    initialX - virtual.x,
                    initialY - virtual.y,
                    boxWidth.coerceAtLeast(80),
                    boxHeight.coerceAtLeast(60)
                )
                val panel = OverlayPanel(box, Color(colorRgb and 0xFFFFFF))
                val win = JWindow()
                win.isAlwaysOnTop = true
                runCatching { win.background = Color(0, 0, 0, 0) }
                win.contentPane = panel
                win.bounds = virtual

                val finish = { ok: Boolean ->
                    if (ok) {
                        result = PositionPicker.Position(
                            box.x + virtual.x,
                            box.y + virtual.y
                        )
                    }
                    win.isVisible = false
                    win.dispose()
                    latch.countDown()
                }
                panel.onConfirm = { finish(true) }
                panel.onCancel = { finish(false) }
                win.isVisible = true
                win.toFront()
                win.requestFocus()
                panel.requestFocusInWindow()
            } catch (t: Throwable) {
                Log.w("YunX-PickerMac", "遮罩创建失败: ${t.message}")
                latch.countDown()
            }
        }
        // 用户可能在遮罩打开很久之后才操作；这里就是一直等它结束
        latch.await()
        return result
    }

    private class OverlayPanel(
        var box: Rectangle,
        private val accent: Color
    ) : JPanel() {

        var onConfirm: () -> Unit = {}
        var onCancel: () -> Unit = {}

        private var dragOffset: Point? = null

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
            isFocusable = true
            val mouse = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1) return
                    if (box.contains(e.point)) {
                        dragOffset = Point(e.x - box.x, e.y - box.y)
                    } else {
                        // 点框外：把框中心挪到点击处，方便一次性到位
                        box.x = e.x - box.width / 2
                        box.y = e.y - box.height / 2
                        clamp()
                        dragOffset = Point(box.width / 2, box.height / 2)
                    }
                    repaint()
                }

                override fun mouseDragged(e: MouseEvent) {
                    val off = dragOffset ?: return
                    box.x = e.x - off.x
                    box.y = e.y - off.y
                    clamp()
                    repaint()
                }

                override fun mouseReleased(e: MouseEvent) {
                    dragOffset = null
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount >= 2) onConfirm()
                }
            }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    when (e.keyCode) {
                        KeyEvent.VK_ESCAPE -> onCancel()
                        KeyEvent.VK_ENTER -> onConfirm()
                        KeyEvent.VK_LEFT -> { box.x -= 1; clamp(); repaint() }
                        KeyEvent.VK_RIGHT -> { box.x += 1; clamp(); repaint() }
                        KeyEvent.VK_UP -> { box.y -= 1; clamp(); repaint() }
                        KeyEvent.VK_DOWN -> { box.y += 1; clamp(); repaint() }
                    }
                }
            })
        }

        private fun clamp() {
            if (box.x < 0) box.x = 0
            if (box.y < 0) box.y = 0
            if (box.x + box.width > width && width > 0) box.x = (width - box.width).coerceAtLeast(0)
            if (box.y + box.height > height && height > 0) box.y = (height - box.height).coerceAtLeast(0)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            // 整屏压暗，但把框内挖空（逐像素透明 → 露出实时桌面）
            val mask = Area(Rectangle(0, 0, width, height))
            mask.subtract(Area(box))
            g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.45f)
            g2.color = Color.BLACK
            g2.fill(mask)
            g2.composite = AlphaComposite.SrcOver
            // 框描边 + 四角标记
            g2.color = accent
            g2.stroke = java.awt.BasicStroke(3f)
            g2.drawRect(box.x, box.y, box.width, box.height)
            g2.stroke = java.awt.BasicStroke(1f)
            val inset = 10
            val corner = 22
            if (box.width > inset * 2 + corner && box.height > inset * 2 + corner) {
                val x0 = box.x + inset
                val y0 = box.y + inset
                val x1 = box.x + box.width - inset
                val y1 = box.y + box.height - inset
                g2.drawLine(x0, y0, x0 + corner, y0); g2.drawLine(x0, y0, x0, y0 + corner)
                g2.drawLine(x1, y0, x1 - corner, y0); g2.drawLine(x1, y0, x1, y0 + corner)
                g2.drawLine(x0, y1, x0 + corner, y1); g2.drawLine(x0, y1, x0, y1 - corner)
                g2.drawLine(x1, y1, x1 - corner, y1); g2.drawLine(x1, y1, x1, y1 - corner)
            }
            // 提示条
            val tip = "拖动主窗口框到目标位置 · 回车 / 双击确认 · Esc 取消"
            g2.font = java.awt.Font("PingFang SC", java.awt.Font.PLAIN, 15)
            val fm = g2.fontMetrics
            val tw = fm.stringWidth(tip)
            val tx = ((width - tw) / 2).coerceAtLeast(12)
            val ty = 72
            g2.color = Color(0, 0, 0, 170)
            g2.fillRoundRect(tx - 14, ty - 22, tw + 28, fm.height + 14, 16, 16)
            g2.color = Color.WHITE
            g2.drawString(tip, tx, ty)
            g2.dispose()
        }
    }
}
