import AppKit

// YunX-Desktop macOS 菜单栏图标辅助进程。
// 用法：yunx-tray-helper <icon.png>
// 选中菜单项后向标准输出打印一行：show / quit，由主进程读取并执行。
// 用独立进程是因为 AWT TrayIcon 在 macOS 会创建拦截鼠标事件的伴生窗口（曾导致主界面点不动）。

final class Handler: NSObject {
    @objc func onShow(_ sender: Any?) {
        print("show")
        fflush(stdout)
    }

    @objc func onQuit(_ sender: Any?) {
        print("quit")
        fflush(stdout)
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory) // 不占 Dock，只留菜单栏图标

let handler = Handler()
let statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)

if CommandLine.arguments.count > 1 {
    let iconPath = CommandLine.arguments[1]
    if let img = NSImage(contentsOfFile: iconPath) {
        img.size = NSSize(width: 18, height: 18)
        // 彩色应用图标：不能设 isTemplate（会把彩色图标压成纯色剪影，这里就变成一块白方块）
        img.isTemplate = false
        statusItem.button?.image = img
    }
}
if statusItem.button?.image == nil {
    statusItem.button?.title = "云析"
}

let menu = NSMenu()
let showItem = NSMenuItem(title: "显示主窗口", action: #selector(Handler.onShow(_:)), keyEquivalent: "")
showItem.target = handler
menu.addItem(showItem)
menu.addItem(NSMenuItem.separator())
let quitItem = NSMenuItem(title: "退出", action: #selector(Handler.onQuit(_:)), keyEquivalent: "")
quitItem.target = handler
menu.addItem(quitItem)
statusItem.menu = menu

// 父进程（Java）退出时 stdin/stdout 断开：监听 stdin EOF 自行退出，避免残留孤儿图标
DispatchQueue.global(qos: .utility).async {
    var buf = [UInt8](repeating: 0, count: 1)
    while true {
        let n = read(STDIN_FILENO, &buf, 1)
        if n <= 0 {
            exit(0)
        }
    }
}

signal(SIGTERM) { _ in exit(0) }

app.run()
