# REPL-driven Todo — ClojureDart + re-dash + socket REPL

一个 macOS 原生 Todo app 的最小示例，重点不是 Todo 本身，而是**让大模型通过 REPL 实时读写全局状态、驱动 UI**。

> Emacs 接入见 [EMACS.md](EMACS.md)，含可直接 load 的 `emacs/cljd-repl.el`。
>
> 前置工具：`clj` / Clojure CLI、Flutter + Xcode（macOS 构建）、Babashka (`bb`)。

---

## 调研结论（先看这个）

### 1. 它不是 nREPL，是 socket REPL

ClojureDart 1.x（Conj 2025 引入、目前 beta）在 `clj -M:cljd flutter` 启动时，由**宿主 JVM** 开一个普通 TCP socket server：

```
🤫 ClojureDart REPL listening on port 59268
```

端口同时写进项目根目录的 `REPL.lock`（第一行是 `port pid`）。连接方式是 `nc localhost <port>`，而不是 nREPL 的 bencode 协议。

**重要：这个 REPL 不是"在 Dart App 里起了一个 evaluator"。** 源码链路是：

```
socket 收到 Clojure form
  → JVM 侧 ClojureDart 编译器把 form 编译成 Dart 片段
  → 通过 flutter run 的 stdin 触发 hot reload
  → 运行中的 Flutter App 执行该片段
  → App 用 [tag =) / [tag o) / [tag e) 前缀把输出打到 stdout
  → JVM 解析前缀，回写到 socket
```

`cljd/build.clj` 里 `eval-to-repl` 会对每个 form 做 `recompile-form` + `trigger-reload`，然后阻塞等 App 的 ack（`[tag !)`）。所以**每次求值都伴随一次热重载**，这是它"能直接看到 App 里所有状态"的原因，也是它偏慢的原因。

### 2. Flutter 专属 REPL 能力

`cljd.user` 默认 require 了：

| 能力 | 用法 |
|---|---|
| `pick!` | 开启 widget picker，鼠标点一个 widget；被选中的 widget 变成 `*1` |
| `*env` | 被选 widget 的所有词法绑定 + `:ctx`（BuildContext）+ `:source-loc` |
| `mount!` | 用参数（默认 `*1`）替换被选 widget；传 `nil` 还原 |
| `*1/*2/*3/*e` | 常规历史值 / 异常 |
| `ns` | 可切 namespace；但 ns 已存在时 require 会被忽略，只切当前 ns |
| `clojure.repl` | **未移植**，`doc` / `apropos` 不能用 |

`f/run` 在 debug 模式自动包一层 `repl-hud`，所以这套能力开箱可用，不需要手写。

### 3. re-dash 是什么

`net.clojars.htihospitality/re-dash` 是 ClojureDart 上的 re-frame 风味框架（1.2.1，2025-08）。API 基本同名：

- `reg-event-db` / `reg-event-fx` / `dispatch` / `dispatch-sync`
- `reg-sub` / `subscribe`，订阅底层是 ClojureDart 的 Cell
- `reg-fx` / `reg-cofx` / interceptors / flows(alpha)

全局状态在 `hti.re-dash.database.impl.app-db/app-db`，是一个 `defonce (atom {})`。**订阅直接订阅这个 atom**，所以 `swap!` 这个 atom 就会触发 UI 重建——这正是 LLM 改状态能驱动 UI 的机制。

---

## 项目结构

```
src/todo/model.cljd   ; 纯 reducer + re-dash event/sub 注册（状态唯一真源）
src/todo/view.cljd    ; 纯视图，只通过 subscribe/dispatch 和状态打交道
src/todo/agent.cljd   ; REPL 控制面：给 LLM 的稳定 API
src/todo/main.cljd    ; 启动、注册、初始化
tools/cljd_repl.bb    ; Babashka 常驻桥接客户端（LLM 直接调）
```

设计要点：**LLM 用的状态转移函数和 UI 按钮用的是同一批纯函数**（`model/add-todo`、`toggle-todo`…）。AI 不会另起一套"魔法改状态"，避免状态与界面逻辑漂移。

---

## 运行

```bash
cd <repo-root>

# 1) 编译验证（不启动 GUI）
clj -M:cljd compile

# 2) 启动 macOS app + REPL watcher
clj -M:cljd flutter -d macos
```

启动后终端会打印 REPL 端口，项目根目录也会生成 `REPL.lock`。

### macOS debug 连不上？两处必改（本示例已改好）

1. **`macos/Runner.xcodeproj/project.pbxproj`**：Flutter 模板默认 `MACOSX_DEPLOYMENT_TARGET = 10.15`，新 Xcode 只支持 ≥12.0，否则 `xcodebuild` 直接失败。
2. **`macos/Runner/DebugProfile.entitlements`**：模板默认 `com.apple.security.app-sandbox = true`。ad-hoc 签名、无 Team ID 的本地 debug 构建在 macOS 27 上会在 `_libsecinit_appsandbox` 处 SIGTRAP（status 133），表现就是：

   ```
   ✓ Built ...app
   Error waiting for a debug connection: The log reader stopped unexpectedly, or never started.
   ```

   把 `com.apple.security.app-sandbox` 改成 `false` 即可。

   排查方法：直接跑二进制看退出码：

   ```bash
   build/macos/Build/Products/Debug/cljd_todo_agent.app/Contents/MacOS/cljd_todo_agent
   echo $?      # 133 = SIGTRAP，且 ~/Library/Logs/DiagnosticReports/*.ips 里出现 _libsecinit_appsandbox
   ```

   注意这不是 WorkBuddy 沙箱、不是代理、也不是防火墙：`flutter doctor` 里 `NO_PROXY` 已包含 localhost，无沙箱模式复现同样结果。

> 真正要发布到 App Store 时再把 sandbox entitlement 开回来，并配置正式签名/Team ID。

---

## LLM / 开发者怎么调 REPL

单条命令，传一个 ClojureDart form：

```bash
# 读全局状态
bb tools/cljd_repl.bb '(todo.agent/state)'

# 给 LLM 看的摘要版
bb tools/cljd_repl.bb '(todo.agent/summary)'

# 改全局状态（同步，UI 立刻重建）
bb tools/cljd_repl.bb '(todo.agent/add! "用 REPL 加一条")'
bb tools/cljd_repl.bb '(todo.agent/toggle! 1)'
bb tools/cljd_repl.bb '(todo.agent/filter! :done)'
bb tools/cljd_repl.bb '(todo.agent/seed!)'

# 走 re-dash 标准事件队列（和点 UI 按钮同一条路径，异步）
bb tools/cljd_repl.bb '(todo.agent/dispatch! [:todo.model/add "走事件队列"])'

# Widget 手术：开启 picker → 在 app 上点一个 widget → 替换它
bb tools/cljd_repl.bb '(pick!)'
bb tools/cljd_repl.bb '(mount! (m/Text "AI 改的标题"))'
bb tools/cljd_repl.bb '(mount! nil)'   ; 还原
```

### 为什么需要一个常驻桥接进程

**别用 `nc` 或"连一次、发一条、断开"的方式调这个 REPL。** 实测：客户端断开后，宿主 JVM 的 REPL 监听线程会 broken pipe，之后所有 eval 全部卡死（终端停在 `Performing hot reload...` 不再前进），只能重启 app。

`tools/cljd_repl.bb` 用 Babashka 实现，首次调用会启动一个小守护进程，它**始终持有那一条到 ClojureDart REPL 的 TCP 连接**，并通过本机 loopback 端口（写在 `.cljd-repl-bridge.port`）给每次 CLI 调用转发 form。这样 LLM 可以想调多少次就调多少次。请求/响应走 EDN，form 和结果都是 Clojure 数据，不用再在 Python 里拼正则。旧版 `tools/cljd_repl.py` 保留作后备，默认入口已切到 `.bb`。

```bash
bb tools/cljd_repl.bb --stop     # 停桥接（重启 app 后也建议先停掉旧桥接）
bb tools/cljd_repl.bb --daemon   # 前台常驻模式（见下方说明）
bb tools/cljd_repl.bb --raw '(pick!)'   # 原样发送，不包 prn/标记
```

> **执行环境注意**：某些 agent/工具环境会在每条命令结束时回收它派生出的子进程，导致自动启动的守护进程在下一次调用时消失；而守护进程一断，宿主 REPL 就废，只能重启 app。在这种环境里先用受管的长驻任务启动 `bb tools/cljd_repl.bb --daemon`，再执行 CLI 调用。普通终端里自动启动即可。

客户端用唯一标记包住 form，只截取 `(prn <form>)` 的结果，不会把 Flutter 日志和 REPL prompt 混进返回值。

**已做像素级实测**（macOS debug 构建）：截图对照确认 REPL 求值真的改了 UI，不只是返回了新状态——
- 改前：标题 `Todo · 0 条 / 完成 0 / 剩余 0`，列表为空
- `(todo.agent/add! "UI-PROOF-12345")` 后：标题变为 `Todo · 1 条 / 完成 0 / 剩余 1`，列表出现 `UI-PROOF-12345 #1`
- `(todo.agent/toggle! 1)` 后：标题变为 `Todo · 1 条 / 完成 1 / 剩余 0`，该条出现删除线

证明链路是：REPL form → 宿主 JVM 编译成 Dart → Flutter hot reload → `swap!` 到 re-dash `app-db` → 订阅重建 widget → 像素变化。

### 给大模型的工具说明（可直接贴给 agent）

```
你有一个 CLI：bb tools/cljd_repl.bb '<clojuredart form>'
它把 form 送进正在运行的 ClojureDart app 的 REPL，并返回求值结果。

规则：
1. 改状态前先 (todo.agent/summary) 看清现状；改完再读一次确认。
2. 只用 todo.agent/* 暴露的函数改状态，不要直接 reset! 内部 atom。
3. 优先 transact 类同步函数（add!/toggle!/filter!/seed!）；
   需要验证和 UI 完全同一路径时用 dispatch!。
4. 一切 UI 变化通过状态发生；不要假设需要手动 setState。
5. 每次求值都会热重载，可能慢；一次调用尽量做完一组操作：
   (do (todo.agent/add! "A") (todo.agent/add! "B") (todo.agent/summary))
6. 需要改 widget 本身时：先 (pick!)，让用户点选，再 (mount! ...)。
```

---

## 坑 / 限制

- REPL 是 beta，求值依赖热重载，明显延迟；命名空间越靠依赖图深处越慢。
- 热重载保留 `defonce` 的 app-db；**热重启（R）会清空状态**。
- 每次 eval 都会 `recompile-form`，别把 REPL 当高频循环用。
- REPL 的 `*print-length*` 是 40、`*print-level*` 是 6，复杂结构可能截断；用 `todo.agent/summary` 拿精简视图。
- `clojure.repl` 的 `doc`/`apropos` 未移植。
- `pick!` 之后 `*env` 才有值；源码位置在 `(:source-loc *env)`。
- app 重启会换 REPL 端口；桥接进程不会自动感知。先 `--stop`，再重新启动 app 和调用。
- 发布构建需要把 App Sandbox entitlement 改回 `true` 并配正式签名。
