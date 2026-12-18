# HTTP 和 TCP 共享业务逻辑

在仓库根目录构建，然后从示例目录启动，以加载限制 HTTP 监听地址的 `config/application.conf` 和 TCP 参数 `config/demo.conf`。仅用于本机开发。

```sh
./gradlew -Pnetonstream.local=false :examples:service-http-tcp:linkDebugExecutableMacosArm64
cd examples/service-http-tcp
./build/bin/macosArm64/debugExecutable/service-http-tcp.kexe
```

TCP 默认监听 `127.0.0.1:19091`。每帧由两个字节的大端无符号长度和 1 到 4096 字节的 UTF-8 正文组成。响应沿用相同格式。另开终端试用以下命令。

```sh
python3 - <<'PY'
import socket
import struct
with socket.create_connection(("127.0.0.1", 19091)) as s:
    reader = s.makefile("rb")
    for value in (b"HELLO", b"SET online", b"GET"):
        s.sendall(struct.pack(">H", len(value)) + value)
        print(reader.read(struct.unpack(">H", reader.read(2))[0]))
PY
curl http://127.0.0.1:18080/status
```

HTTP 响应的 `data` 应为 `online`。两个入口共享由 KSP 装配的 StatusLogic，内含受 Mutex 保护的单值内存缓存。退出后值丢失。HELLO 只演示身份从空到 guest 的变化，任何客户端都能通过。真实应用应替换为凭证验证和授权。

## 调度与资源

- [TcpServer.kt](src/nativeApp/kotlin/TcpServer.kt) 由服务实例持有。两个 Reactor 管理最多 128 条连接。每个连接顺序调用 Framed.serveLoop。仅字符串和会话进入业务链，响应回到原 Reactor 编码写出。
- [Messages.kt](src/nativeApp/kotlin/Messages.kt) 中的共享 Handler 和 Dispatcher 使用构造注入。身份归每条连接独有的 DemoSession 管理。禁止将会话保存在共享组件字段中。
- 整个服务共享一个 MessagePipeline。默认 16 个在途、16 个排队，超出时返回 BUSY。等待期间暂停该连接后续分发。调整上限只影响该管道。应用可在启动时绑定 NetonExecution 并传入 Dispatchers.Default.limitedParallelism(n) 限制执行并行度。阻塞操作须显式切换到 execution.blocking。

## 消息策略和观察

StatusHandler 使用普通的 `read` 和 `update` 方法，由 DemoDispatcher 显式调用。发送空值 `SET ` 会抛出 EmptyStatus，策略将其映射为 EMPTY，原连接可以继续 GET。示例限制排队 1 秒、执行 5 秒，超时返回 TIMEOUT。未指定策略时不设期限，错误交给调用方。超时不保证数据库写入已撤销。

可在 MessagePolicy 中通过 `observe` 收集 `outcome` 和 `elapsed`。同步回调应快速返回。读取管道的 `inFlight` 和 `queued` 获取当前近似值。服务状态通过 `ServiceRegistry.status` 的 StateFlow 读取，包含代次、重启次数和准入状态。

应用可绑定 `NetonExecution(cpu = Dispatchers.Default.limitedParallelism(2))`，再对 CPU 密集代码显式使用 `withContext(context.execution.cpu)`。默认 cpu 复用 worker，阻塞调用仍使用 blocking。自建线程池的提供方负责在服务结束后回收。

## 回环验证

```sh
python3 smoke.py build/bin/macosArm64/debugExecutable/service-http-tcp.kexe
```

脚本使用临时配置和端口，覆盖半包、粘包、非法长度、匿名拒绝、会话隔离、跨入口读取、过载后恢复、SIGTERM 和端口重绑。非法长度会触发一条预期的连接关闭日志。

并发阶段故意收紧至 2 个在途和 1 个排队，48 个 TCP 客户端各读 50 次，同时 4 个 HTTP 客户端各读 12 次。脚本写入临时 `service.conf`，设置 `[demo]` 下的 `parallelism = 2` 和 `maxInFlight = 2`。仅成功请求参与延迟统计。BUSY 数量随调度变化，确定性的拒绝和取消测试见 Core 的 MessagePipelineTest。进程 RSS 是并发前后的采样值。

## Redis 与 SQLite 集成夹具

默认入口使用内存值。以下命令从仓库根目录构建存储版本，切换入口并复用相同的 Controller、Service、Dispatcher 和 Handler。需要本机可运行的 redis-server，脚本在临时目录独立启动和停止 Redis，数据库为单连接 SQLite 内存库。

```sh
./gradlew -Pnetonstream.local=false -Pservice.storage=true -Pneton.database.driver=sqlite :examples:service-http-tcp:linkDebugExecutableMacosArm64
python3 examples/service-http-tcp/smoke.py examples/service-http-tcp/build/bin/macosArm64/debugExecutable/service-http-tcp.kexe --redis-server redis-server --seconds 120
```

脚本分别占用两个端口验证启动回滚。TCP 写入后清理缓存，HTTP 从数据库读取并填充 Redis。脚本通过独立 Redis 连接核对并删除缓存，再次通过 HTTP 验证回源。并发阶段 HTTP 通过 `GET /stored` 每次读取 SQLite，TCP 经共享 Logic 读取 Redis。全应用最多 8 个业务调用，数据库预算为 1。输出成功数、BUSY、HTTP 503、成功请求延迟和进程 RSS，每轮结束检查两个入口恢复。还原默认入口时去掉两个存储参数重新编译。

## 可选的三协议回环验证

使用内存版本，构建时指定 `-Pservice.websocket=true`。独立入口安装 WebSocket，KSP 把 `/probe/status` 绑定到和 HTTP、TCP 共用的 StatusLogic。默认构建不依赖 WebSocket。以下命令从仓库根目录执行，客户端需要 Python 和 websockets 14.1。

```sh
./gradlew -Pnetonstream.local=false -Pservice.websocket=true :examples:service-http-tcp:linkReleaseExecutableMacosArm64
python3 examples/service-http-tcp/mixed.py examples/service-http-tcp/build/bin/macosArm64/releaseExecutable/*.kexe --mixed --seconds 300
```

Linux x64 换用 `linkReleaseExecutableLinuxX64` 和 `linuxX64`。省略构建属性和 `--mixed` 可复跑双协议对照。每轮输出 JSON，故障恢复、过载和停机阶段另输出文本。负载发生器与服务端同机，数据只用于回归。运行 24 小时可设 `--seconds 86400`，需要另行评估资源趋势。

### RC-09 慢读端

仅带 WebSocket 的示例识别 `SLOW` 与 `PROGRESS`。前者独占一个探针，最多尝试 4096 个 8 KiB 二进制帧。后者从独立连接读取已提交帧数，空闲时为 -1。不要在业务端点开放这两个测试指令。

`mixed.py --mixed` 在握手后停止读取，以发送进度停滞确认压力生效。四轮各执行 HTTP、TCP、WebSocket 各 250 次，检查进度仍停滞和 RSS 增量不超过 32 MiB。断开后 5 秒内须释放探针，再验恢复、BUSY、停机与端口复用。RSS 阈值仅用于本样本，精确队列预算由 RuntimeTest.saturatedSenderIsWokenByClose 单独验证。
