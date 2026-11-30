# HTTP 路由诊断

默认关闭。需要时在应用入口安装导出器：

```kotlin
import neton.http.diagnostics.HttpRouteDiagnosticExporter
import neton.http.diagnostics.httpRouteDiagnostics

Neton.run(args) {
    http { }
    httpRouteDiagnostics(
        exporter = HttpRouteDiagnosticExporter { event -> mySink.export(event) },
        capacity = 256,
        shutdownMillis = 1_000,
        sampleEvery = 1,
    )
}
```

事件表示匹配路由的分发完成，不表示响应已发到网络、客户端已收到响应，或 WebSocket 连接已结束。静态路由模板可作指标标签；不得把高基数的关联 ID 作标签。启用后，协程日志与事件使用同一个服务端生成的关联 ID，不信任客户端的请求 ID 或追踪头。导出器拿不到请求或响应对象、原始路径和查询、请求头、正文、凭证、身份、对端地址或原始异常。

请求只尝试入队，不等待导出器。队列满时丢弃新事件，`HttpRouteDiagnostics.counts()` 可读取已导出、丢弃和失败计数；未抽中的请求不进入计数。停机关闭入队并在配置期限内排空，超时取消导出任务并丢弃剩余事件。宿主实现仍需使用可取消且有超时的 I/O；框架不能强制终止外部阻塞调用，也不能回滚已发生的外部副作用。
