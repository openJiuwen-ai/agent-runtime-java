# com.openjiuwen.service.adapters.agentcore.harness.tools.HarnessToolRegistry

## class HarnessToolRegistry

```java
public final class HarnessToolRegistry
```

一方工具的注册表。按注册顺序保存 provider，构建时把各 provider 的工具按序合并。

## 方法

| Signature | Description |
| --- | --- |
| `static HarnessToolRegistry defaults()` | 创建单 Agent 运行时使用的注册表，已按顺序注册 `workspace`、`send_file`、`skill_package`、`command`、`web`、`todo`、`memory` 七组 provider。 |
| `HarnessToolRegistry register(HarnessToolProvider provider)` | 注册一个 provider；provider 或其 id 为空、或 id 已注册时抛 `IllegalArgumentException`。 |
| `List<Tool> build(HarnessToolContext context)` | 构建工具实例列表。 |

## 构建结果

| 上下文的命令运行时 | 结果 |
| --- | --- |
| 为 `null` | 18 个工具，不含命令工具 |
| 非 `null` | 21 个工具，含 `bash`、`process_status`、`process_stop` |

工具的 Core 资源 id 以 `harness.` 为前缀；模型可见名不带前缀。

## 说明

- provider id 在同一注册表内必须唯一。
- provider 的 `order()` 决定其工具在结果中的位置；未覆写 `order()` 的 provider 默认排最后。
