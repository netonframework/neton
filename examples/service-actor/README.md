# Neton Service + Actor

两个服务共享一份玩家逻辑。三个请求同时领取奖励，其中两个来自同一角色，另一个来自不同区的同号角色。示例使用进程内消息，通过检查后自行退出，无需监听端口或启动数据库。

## 运行

在 Neton 仓库根目录执行。已有 Actor A2 源码时可跳过克隆，并按实际位置调整 `actor.sourcesDir`。

```sh
git clone https://github.com/netonframework/actor.git ../actor
./gradlew -Pnetonstream.local=false -Pactor.sourcesDir=../actor \
  :examples:service-actor:runDebugExecutableMacosArm64
```

在 Linux x64 或 ARM64 主机上分别使用 `runDebugExecutableLinuxX64` 或 `runDebugExecutableLinuxArm64`。不传 `actor.sourcesDir` 时，Gradle 不加载本示例。该路径相对于 Neton 根目录，也可以使用绝对路径。

已验证的 Actor A2 版本为 [346359f](https://github.com/netonframework/actor/tree/346359fdbe873d312a60e22a9978512b473e05dc)。Actor 尚未发布。Neton 和 Actor 统一使用 Kotlin 2.5.0。Gradle 通过组合构建将 `com.netonstream:actor:0.1.0-SNAPSHOT` 替换为指定目录独立构建的 Actor KLIB，只有本示例依赖该库。

预期输出包含以下三行。哪一个请求先领取成功由并发调度决定。

```text
Realm 1 / role 7: one grant, one duplicate
Realm 2 / role 7: independent grant
Player actors drained
```

## 调用过程

```text
DemoService → MessagePipeline → ClaimDispatcher → ClaimHandler
                                                      ↓
PlayerService → PlayerDirectory ←──────────────── PlayerLogic
                       ├── (1, 7) → Granted → AlreadyClaimed
                       └── (2, 7) → Granted
```

1. [Main.kt](src/nativeApp/kotlin/Main.kt) 使用 `Neton.run()`。KSP 发现两个 Service 和共享的 Logic、Dispatcher、Handler。PlayerService 每代在 Neton worker 上创建独立的 Actor 系统，发布目录后调用 ready。
2. DemoService 声明依赖 players，等全局准入打开后并发发送三个请求。MessagePipeline 管理入口并发，处理器把业务键交给 PlayerLogic。
3. [Players.kt](src/nativeApp/kotlin/Players.kt) 中的 PlayerLogic 只读取当前服务代次发布的目录和准入信号。按键 ask 的期限取入口剩余时间和 Actor 默认值的较小者。ServiceContext、连接和会话都不会进入邮箱。
4. PlayerActor 在检查和修改领取标记之间主动挂起。同键仍串行，业务上的重复领取以 Completed 回复。Unknown 可能已经产生副作用，示例不会自动重试。
5. DemoRun 仅用于通知演示结束。正常结束或 beforeDrain 会解除等待。PlayerService 按身份移除目录、关闭准入，随后 withActorSystem 排空消息并清理资源。

## 接入实际业务

可以把 DemoService 替换为 TCP 或 HTTP 入口。复用 PlayerLogic，使用经过授权的玩家键。常驻服务应使用每代独立的结束信号，移除一次性的 DemoRun。

示例状态仅在当前 Actor 的生命周期内有效。生产领奖要持久化角色、活动和领取记录，在同一事务中完成去重和发放。重启、多进程和跨角色交易需要由业务层保证一致性。长期运行还应在离线后按代次回收玩家，并根据测量结果配置容量。
