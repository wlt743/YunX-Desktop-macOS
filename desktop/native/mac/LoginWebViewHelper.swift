import AppKit
import WebKit

// YunX-Desktop macOS 登录窗口（WKWebView / Safari 内核）。
// 用法：yunx-login-helper <login-url> <window-title>
// stdout 协议（每行一条，字段用 \t 分隔）：
//   cookies\t<base64(JSON 数组 [{name,value,domain}])>   全量 Cookie，变化时才发
//   loaded\t<url>                                        页面加载完成
//   error\t<message>                                     加载失败
//   closed                                               窗口被用户关闭
// stdin 命令：focus（把窗口提到前台）/ close（关闭窗口）

func emit(_ line: String) {
    print(line)
    fflush(stdout)
}

final class NavDelegate: NSObject, WKNavigationDelegate, WKUIDelegate {
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        emit("loaded\t\(webView.url?.absoluteString ?? "")")
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        emit("error\t\(error.localizedDescription)")
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        // -999 = NSURLErrorCancelled，页面跳转/重定向时常见，不算错误
        if (error as NSError).code != NSURLErrorCancelled {
            emit("error\t\(error.localizedDescription)")
        }
    }

    // target=_blank：在当前窗口直接打开，避免弹窗被浏览器策略拦掉
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if navigationAction.targetFrame == nil, let url = navigationAction.request.url {
            webView.load(URLRequest(url: url))
        }
        return nil
    }
}

final class WinDelegate: NSObject, NSWindowDelegate {
    func windowWillClose(_ notification: Notification) {
        emit("closed")
        exit(0)
    }
}

let args = CommandLine.arguments
guard args.count >= 3, let startURL = URL(string: args[1]) else {
    fputs("usage: yunx-login-helper <login-url> <window-title>\n", stderr)
    exit(2)
}
let windowTitle = args[2]

let app = NSApplication.shared
app.setActivationPolicy(.accessory) // 不额外占 Dock，窗口自己会激活

let config = WKWebViewConfiguration()
config.websiteDataStore = .default()
config.preferences.javaScriptCanOpenWindowsAutomatically = true

let frame = NSRect(x: 0, y: 0, width: 1080, height: 760)
let webView = WKWebView(frame: frame, configuration: config)
webView.autoresizingMask = [.width, .height]

let navDelegate = NavDelegate()
webView.navigationDelegate = navDelegate
webView.uiDelegate = navDelegate

let window = NSWindow(contentRect: frame,
                      styleMask: [.titled, .closable, .miniaturizable, .resizable],
                      backing: .buffered,
                      defer: false)
window.title = windowTitle
window.contentView = webView
window.setFrameAutosaveName("YunXLoginWindow")
let winDelegate = WinDelegate()
window.delegate = winDelegate
window.center()
window.makeKeyAndOrderFront(nil)
app.activate(ignoringOtherApps: true)

webView.load(URLRequest(url: startURL))

// 轮询 WKHTTPCookieStore：包含 HttpOnly Cookie（document.cookie 读不到它们），变化时推送全量
var lastCookiesB64 = ""
Timer.scheduledTimer(withTimeInterval: 0.8, repeats: true) { _ in
    webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { cookies in
        let arr = cookies.map { c -> [String: String] in
            return ["name": c.name, "value": c.value, "domain": c.domain]
        }
        if let data = try? JSONSerialization.data(withJSONObject: arr, options: []) {
            let b64 = data.base64EncodedString()
            if b64 != lastCookiesB64 {
                lastCookiesB64 = b64
                emit("cookies\t\(b64)")
            }
        }
    }
}

// stdin 命令 / 父进程退出（EOF）自动退出
DispatchQueue.global(qos: .utility).async {
    while true {
        guard let line = readLine(strippingNewline: true) else {
            exit(0)
        }
        switch line.trimmingCharacters(in: .whitespaces) {
        case "focus":
            DispatchQueue.main.async {
                app.activate(ignoringOtherApps: true)
                window.makeKeyAndOrderFront(nil)
            }
        case "close":
            DispatchQueue.main.async {
                window.close()
            }
        default:
            break
        }
    }
}

signal(SIGTERM) { _ in exit(0) }

app.run()
