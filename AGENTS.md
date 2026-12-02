# Agent notes

这是一个 ClojureDart + re-dash 的 macOS Todo 示例。运行中的 app 带 socket REPL（不是 nREPL）。

## 与运行中的 app 交互

```bash
cd <repo-root>
python3 tools/cljd_repl.py '<clojuredart form>'
```

端口从 `REPL.lock` 读取；app 必须先由 `clj -M:cljd flutter -d macos` 启动。

CLI 会自动启动一个常驻桥接进程，它长期持有到 ClojureDart REPL 的唯一 TCP 连接。
**不要自己用 nc 连了就断开**——那会让宿主 REPL 永久卡死。app 重启后先
`python3 tools/cljd_repl.py --stop` 再调用。

若 debug 连不上：检查 `macos/Runner/DebugProfile.entitlements` 里
`com.apple.security.app-sandbox` 必须为 `false`（本地 ad-hoc 签名），
`macos/Runner.xcodeproj/project.pbxproj` 的 `MACOSX_DEPLOYMENT_TARGET` 为 `12.0`。

## 操作规范

1. 改状态前先 `(todo.agent/summary)`，改后复查。
2. 只用 `todo.agent/*` 的函数改状态：`add!` / `toggle!` / `remove!` / `rename!` / `filter!` / `clear-done!` / `seed!` / `transact!` / `dispatch!`。不要直接 `reset!` re-dash 内部 atom。
3. 多条操作放一个 form 里：
   `(do (todo.agent/add! "A") (todo.agent/toggle! 1) (todo.agent/summary))`
4. UI 由 `app-db` 驱动，改完状态不要手动刷 widget。
5. 需要替换 widget 本身：`(pick!)` → 用户点选 → `(mount! (m/Text "..."))` → `(mount! nil)` 还原。
6. 每次 eval 都触发热重载，可能慢；不要写轮询循环。
7. `clojure.repl` 的 `doc`/`apropos` 在此 REPL 不可用。

## 修改代码时

- 状态转移逻辑只写在 `src/todo/model.cljd` 的纯函数里，UI 事件和 `todo.agent` 都复用它们。
- 视图只通过 re-dash 的 `subscribe` / `dispatch` 访问全局状态。
- 改完源码跑 `clj -M:cljd compile` 验证。
