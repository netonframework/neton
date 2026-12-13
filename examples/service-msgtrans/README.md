# msgtrans Service

这是 examples 下的可执行示例，随源码提供，不发布 Maven 包。仅示例直接依赖已发布的 `com.netonstream:msgtrans:0.5.1`。Core 只负责生命周期和业务调度。两条 Reactor 线程处理 TCP，请求处理器通过 ServiceContext 进入有界 MessagePipeline，返回原始负载。夹具保留 BUSY 和 UNAVAILABLE 两个响应值，实际协议应定义独立的错误类型。仅用于本机测试。

```sh
./gradlew -Pnetonstream.local=false :examples:service-msgtrans:linkDebugExecutableMacosArm64
cd examples/service-msgtrans
python3 smoke.py build/bin/macosArm64/debugExecutable/service-msgtrans.kexe
```

脚本自己构造 v1 帧，核对响应类型、请求编号、业务类型和负载。一个连接只写不读直到产生背压，另一个仍能请求应答。停机后确认进程正常退出并重新绑定端口。

手动运行时从本目录启动可执行文件，读取 `config/rpc.conf`，默认监听 `127.0.0.1:19092`。连接和接收循环均由服务持有，停机时关闭监听、取消会话并等待额外 Reactor 退出。
