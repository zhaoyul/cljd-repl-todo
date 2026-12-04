# 在 Emacs 里使用 ClojureDart REPL 开发 Todo App

ClojureDart 的 REPL 是 **JVM 侧的 socket REPL，不是 nREPL**，所以 CIDER 连不上。  
正确姿势是：让 Emacs 保持**一条持久 TCP 连接**，form 由宿主 JVM 编译成 Dart、经 hot reload 在 App 内执行。

本目录提供 `emacs/cljd-repl.el`：一个可直接 load 的小客户端，配合项目里已有的  
`tools/cljd_repl.bb` 桥接使用。

> ⚠️ 最重要的规矩：**不要连一次、发一条、然后断开**。  
> 任何连接关闭都会让宿主 REPL broken pipe 并永久卡死，只能重启 App。  
> 下文两种方式都保持长连接。

---

## 1. 配置

把下面代码加进 `~/.emacs.d/init.el`（路径按你的实际位置改）：

```elisp
(add-to-list 'load-path "/path/to/cljd-repl-todo/emacs")
(require 'cljd-repl)

(setq cljd-repl-root "/path/to/cljd-repl-todo")

;; 可选：安装建议的快捷键
(cljd-repl-setup-keys)
```

`cljd-repl-root` 也可以不设，客户端会从当前目录向上找 `deps.edn`。

需要 `nc`（macOS 自带）；`bb`（Babashka）用于桥接 CLI。

---

## 2. 启动 App

在 Emacs 里：

```
M-x cljd-repl-start-app
```

它执行 `clj -M:cljd flutter -d macos`，日志出现在 `*cljd-app*` buffer。  
等到看到：

```
🤫 ClojureDart REPL listening on port 58644
```

端口同时写进项目根目录的 `REPL.lock`，Emacs 会自动读取。

> 如果 App 之前是手动启动的，也可以直接用，只要 `REPL.lock` 存在。

---

## 3. 两种用法

### A. 原生 REPL buffer（交互式，最接近官方做法）

直接用 Emacs 内置的 `run-lisp`（Emacs 30 之前叫 `inferior-lisp`），**零配置、不装任何包**，  
这就是官方 README 说的那套流程。

**Emacs 30+**（`inferior-lisp.el` 已并入 `lisp-mode.el`，命令改名 `run-lisp`）：

```
C-u M-x run-lisp
```

在提示符输入（端口按实际改，见 `REPL.lock` 第一个数字）：

```
nc localhost 55741
```

**Emacs 29 及更早**：

```
C-u M-x inferior-lisp
```

同样输入 `nc localhost 55741`。

两者打开的 buffer 都叫 `*inferior-lisp*`，出现 `cljd.user=>` 提示符后直接逐行敲 form、回车求值：

```clojure
(todo.agent/summary)
(todo.agent/add! "从 inferior-lisp 加的")
(+ 1 2)                       ; => 3
(keys *env)                   ; pick! 之后才有
```

实测回显就是干净的结果 + 提示符：

```
cljd.user=> (todo.agent/summary)
{:filter :all, :todos [], :stats {:open 0, :done 0, :total 0}}
cljd.user=>
```

> 想省掉每次输命令：配置里加 `(setq inferior-lisp-program "nc localhost 55741")`，  
> 之后 `M-x run-lisp` 直接连。端口每次重启 App 会变，注意同步更新。

**两个铁律**：

1. 一次敲**一个完整 form 一行**——socket REPL 逐行读，多行 form 要在同一行写完。
2. **不要 kill `*inferior-lisp*` buffer**，连接一断宿主 REPL 永久卡死，只能重启 App。

本项目的 `M-x cljd-repl-open` 是等价封装：底层同样是 `nc localhost <port>` 长连接，  
只是自动从 `REPL.lock` 读端口、省去手输。

```
M-x cljd-repl-open
```

会打开 `*cljd-repl*`。

直接在里面写 ClojureDart form：

```clojure
(todo.agent/summary)
(todo.agent/add! "从 Emacs 加的一条")
(todo.agent/toggle! 1)
(keys *env)          ; pick! 之后才有
```

**不要 kill 这个 buffer**，否则连接断开、REPL 作废。想退出先重启 App。

### B. 干净结果的命令式调用（推荐给脚本/大模型）

这些命令走 `tools/cljd_repl.bb`，它持有唯一一条 TCP 连接，只把 `(prn form)` 的结果回传，  
不混入 Flutter 日志和 REPL prompt。

| 命令                             | 作用                           |
| ------------------------------ | ---------------------------- |
| `M-x cljd-repl-eval`           | 提示输入一个 form 并求值              |
| `M-x cljd-repl-eval-last-sexp` | 求值光标前的 sexp                  |
| `M-x cljd-repl-eval-region`    | 求值选中区域                       |
| `M-x cljd-repl-summary`        | 打印 `(todo.agent/summary)`    |
| `M-x cljd-repl-add`            | 提示标题，添加 todo                 |
| `M-x cljd-repl-toggle`         | 提示 id，切换完成态                  |
| `M-x cljd-repl-filter`         | 输入 `all` / `active` / `done` |
| `M-x cljd-repl-raw`            | 原样发送（用于 `pick!`）             |
| `M-x cljd-repl-start-app`      | 启动 App                       |
| `M-x cljd-repl-open`           | 打开原生 REPL buffer             |
| `M-x cljd-repl-stop-bridge`    | 停桥接（重启 App 前先执行）             |

结果在 minibuffer 显示，同时存到 `*cljd-repl-result*`。

---

## 4. 典型开发循环

1. 在 `src/todo/model.cljd` 改 reducer；保存后宿主会自动 hot reload。
2. 先读状态：
   ```elisp
   M-x cljd-repl-summary
   ```
3. 从 Emacs 驱动状态（和 UI 按钮走同一批纯函数）：
   ```elisp
   M-x cljd-repl-add        ; 输入 "写周报"
   M-x cljd-repl-toggle     ; 输入 1
   M-x cljd-repl-filter     ; 输入 done
   ```
   或者在 `.cljd` 文件里把光标放在 form 末尾按 `C-c r e`。
4. 看 macOS 窗口：header 计数、列表项、删除线都会真实变化，不需要手动刷新。
5. 改完再读一次确认：
   ```elisp
   M-x cljd-repl-summary
   ```

### Widget 手术（`pick!` / `mount!`）

```elisp
M-x cljd-repl-raw        ; 输入 (pick!)
```

然后到 App 窗口点一个 widget，再：

```elisp
M-x cljd-repl-eval       ; 输入 (mount! (m/Text "AI 改的标题"))
M-x cljd-repl-eval       ; 输入 (mount! nil)   ; 还原
```

`pick!` 必须用 `cljd-repl-raw`，因为桥接默认会包一层 `prn`/标记。

---

## 5. 快捷键

`M-x cljd-repl-setup-keys` 安装：

| 键         | 命令                         |
| --------- | -------------------------- |
| `C-c r e` | `cljd-repl-eval-last-sexp` |
| `C-c r r` | `cljd-repl-eval-region`    |
| `C-c r s` | `cljd-repl-summary`        |
| `C-c r o` | `cljd-repl-open`           |
| `C-c r a` | `cljd-repl-start-app`      |

在 `clojure-mode` 下前两个键会绑定到 mode map，不冲突 CIDER 默认键。

---

## 6. 故障排查

| 现象                    | 原因 / 处理                                                                                 |
| --------------------- | --------------------------------------------------------------------------------------- |
| `No REPL.lock`        | App 还没启动；先 `M-x cljd-repl-start-app`                                                    |
| `REPL eval timed out` | 宿主 REPL 已废（通常是连接被关过）；先 `M-x cljd-repl-stop-bridge`，重启 App                               |
| App 窗口没到前台            | 执行 `open -a build/macos/Build/Products/Debug/cljd_todo_agent.app`                       |
| macOS debug 连不上       | 本项目已修：`MACOSX_DEPLOYMENT_TARGET=12.0`、`DebugProfile.entitlements` 里 `app-sandbox=false` |
| 想临时关桥接                | `M-x cljd-repl-stop-bridge`；重启 App 后旧桥接必须停掉                                             |

**记住**：桥接/REPL buffer 的生命周期跟着 App。重启 App 时先停桥接，再启动 App，  
然后重新发一次求值让 Emacs 侧自动重建连接。

---

## 7. 为什么不用 CIDER / nREPL

官方明确写的是 socket REPL（`🤫 ClojureDart REPL listening on port ...`），  
协议不是 nREPL，CIDER 的 `cider-connect` 用不了。  
Emacs 侧只能：

- `inferior-lisp` / `comint` + `nc` 保持长连接（本文的 `cljd-repl-open`），或
- 走项目自带的桥接 CLI（本文的 `cljd-repl-eval` 系列）。

两者都只是"把 form 送进 REPL"，真正的状态真源仍是 `todo.model` 的 reducer，  
REPL 和 UI 共用它，不会出现 AI 改的状态和界面逻辑漂移。
