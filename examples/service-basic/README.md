# Core Service 示例

```sh
./gradlew -Pnetonstream.local=false :examples:service-basic:runDebugExecutableMacosArm64
```

预期输出包含 `Service message received`，两个服务都完成后进程退出。示例不安装 HTTP 或路由。KSP 按 `@Service` 生成工厂，两个实例通过构造器拿到同一份 `SharedState`。要使用自动装配，导入 `neton.application.Neton`。原有 `neton.core.Neton` 仍使用显式模块列表。不要重复传入已经自动装配的初始化器。

- 应用源码内的 `@Service` 可以和本地 `@Logic` 一起使用。库模块保留 `neton.moduleId`，在应用的 `neton.modules` 中显式选择模块。
- `init()` 准备资源。`run()` 必须等待该实例全部工作结束，子任务使用结构化并发。不能在应用事件循环中执行阻塞式网络循环。默认在 init 成功并进入 run 后允许依赖启动。需等待监听成功的服务注入 `ServiceReadiness` 并调用一次 `ready()`。
- 应用停止时，可选的 `DrainableService.beforeDrain()` 负责关闭准入、解除等待。服务取消后 `stop()` 清理资源，也要能处理部分初始化失败。所有超时依赖协作式取消。
- `dependsOn` 指定启动顺序和运行期准入依赖。`ServiceContext.accepting` 在全局就绪后打开，依赖中断时沿依赖链关闭，恢复就绪后重新打开。旧实例的准入不会恢复。任务入口可以等待 `accepting.first { it }` 或在每次接收新工作时调用 `requireAccepting()`。监听服务应先完成绑定并通知 ready，再检查准入，避免启动互等。
- 使用 ServiceContext 或 SessionContext 的 MessagePipeline 自动检查准入，不可用时抛出 ServiceUnavailableException。其他自定义上下文和原始流由入口自行检查。已开始的调用继续按各自超时及取消策略收尾。
- 必需服务在全局就绪之前返回会中止启动。不要在其他对象中缓存一个可重启的服务实例。默认必需服务失败会使应用退出，`required = false` 允许独立服务失败。订阅 `ServiceTerminated` 可以观测每一代的退出。
- HTTP 混合运行时照常在入口安装 `http { }`、`routing { }`。最后一个业务服务正常返回不关闭仍在运行的 HTTP。

可选的 `config/service.conf` 示例（时间单位为毫秒）：

```toml
[inbox]
enabled = true
startupTimeoutMs = 30000

[inbox.restart]
policy = "on-failure"
delayMs = 3000
maxDelayMs = 60000
maxAttempts = 5
resetAfterMs = 300000
```

默认策略为 `never`。应用就绪后，`on-failure` 对异常退出重试，`always` 也处理正常返回。等待时间按两倍递增至上限。关停、取消和清理失败均禁止重启。每次重试都创建新实例，应用级依赖继续复用。
