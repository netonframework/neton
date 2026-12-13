# TCP Echo Service

这个示例只使用 Neton Core、KSP、Coroutines 和 Neton IO。入口是生成的 `neton.application.Neton.run(args)`，不需要 HTTP、路由或手写模块注册。

## macOS ARM64

在仓库根目录编译，再从示例目录运行，以便加载 `config/echo.conf`。

```sh
./gradlew -Pnetonstream.local=false :examples:service-tcp:linkDebugExecutableMacosArm64
cd examples/service-tcp
./build/bin/macosArm64/debugExecutable/service-tcp.kexe
```

默认只监听 `127.0.0.1:19090`，最多同时接入 256 条连接。可在启动时传入 `--echo.port=19091` 或修改配置文件。另开终端连接，输入任意一行即可收到原文。

```sh
nc 127.0.0.1 19090
```

## 生命周期

- `EchoService` 管理独立的 Reactor 线程。监听绑定成功后才调用 `ServiceReadiness.ready()`，端口冲突会让启动失败。
- `listenGroup` 限制并发数，为每条连接创建协程，处理结束后回收连接。`EchoLogic.handle` 直接接收原生 `IoStream`。TCP 没有消息边界，示例按字节回显，不假设一次读取等于一条消息。
- 停机时在 Reactor 内停止接入，给现有连接 500 毫秒排空时间，然后取消余下连接并等待退出。取消启动或服务任务也会唤醒 Reactor。

## 回环测试

在示例目录运行以下命令。测试使用临时配置和本机动态端口，自动启动和停止服务，检查并发二进制收发、断开重连、重复绑定失败、空闲连接停机及同端口重新启动。

```sh
python3 smoke.py build/bin/macosArm64/debugExecutable/service-tcp.kexe
```
