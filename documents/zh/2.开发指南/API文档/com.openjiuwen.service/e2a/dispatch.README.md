# com.openjiuwen.service.e2a.dispatch

`E2ADispatcher` 是 RPC 名唯一的解释位置。WebSocket 与 HTTP 都调用它，因此路由、会话互斥、审批恢复和中断语义保持一致。

## 路由规则

| RPC | 处理 |
| --- | --- |
| `session.selection.set` | 调用 `E2ARequestHandler.setSessionSelection`，返回单帧结果。 |
| `session.permission.get` / `set` | 调用对应权限处理器，返回单帧结果。 |
| `chat.send` | 注册会话执行并进入统一对话流程。 |
| `chat.user_answer`、`chat.resume` | 复用统一对话流程；只有存在待审批交互且答复匹配时才恢复执行。 |
| `chat.interrupt` | 先标记活动流取消，再调用业务处理器停止模型循环和前台命令。 |
| 未知名称 | 返回 `METHOD_NOT_FOUND`。 |

## 执行保证

- 同一会话已有活动对话时，新请求返回 `SESSION_BUSY`。
- 存在待审批交互但请求不是匹配答复时，返回 `APPROVAL_PENDING`；`answers` 必须是列表，且 `source` 为空或以 `_interrupt` 结尾才可恢复。
- 流式帧按提交顺序编号，关闭帧最后发送；会话执行状态在通道关闭时释放。
- 中断被业务处理器拒绝时撤销活动流的取消标记；成功时清理待审批记录。没有活动执行时仍可成功返回，`cancelled=false`。
- 连接断开只标记该连接的活动流取消；服务关闭时取消所有活动流并清理登记状态。

## 源码路径

`service/agent-service-e2a/src/main/java/com/openjiuwen/service/e2a/dispatch/`
