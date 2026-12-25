# com.openjiuwen.service.server.session

会话与历史的文件存储。不依赖 Spring，可脱离容器单独使用。

## 类

| Class | Description |
| --- | --- |
| `SessionStore` | 存储接口：创建、查询、列表、重命名、删除、历史追加与分页、`processing` 标志、权限与模型更新、上下文用量。 |
| `FileSessionStore` | 文件实现。目录布局与 Python 侧一致，模型和权限更新使用会话锁与原子写入。 |
| `SessionMetadata` | 会话元数据：id、频道、用户、标题、模式、模型、计数、`processing` 标志、时间戳。 |
| `SessionCreateRequest` | 创建请求：会话 id、标题、模式、`create_token`。 |
| `SessionCreateResult` | 创建结果：会话 id 与是否为本次新建。 |
| `HistoryRecord` | 一条历史记录。 |
| `HistoryPage` | 一页历史及其分页信息。 |
| `SessionPage` | 一页会话列表及其总数。 |
| `SessionContextUsage` | 上下文用量。 |

## 目录布局

```text
<sessions-root>/
├── .locks/                 每会话一把文件锁
├── .create-tokens/         create_token → session_id 的幂等记录
└── <session_id>/
    ├── metadata.json       元数据，含 processing 标志
    ├── history.jsonl       历史，只追加
    └── context-usage.json  上下文用量
```

## 保证

| 保证 | 说明 |
| --- | --- |
| 元数据原子写入 | 先写临时文件再移动，读者不会看到半截文件。 |
| 历史只追加 | 追加不会改写已有行。 |
| 计数与追加同步 | 元数据里的消息数与历史行数在同一把锁内更新。 |
| 不穿过符号链接 | 文件级链接读作不存在，写入口拒绝；会话根目录是链接时抛 `IllegalArgumentException`。 |
| `create_token` 幂等 | 同一令牌的并发创建只产生一个会话。 |
| 启动时重置 | `resetProcessing()` 清掉上一进程遗留的 `processing` 标志，返回无法清理的会话 id。 |
| 权限原子更新 | `updatePermissionSelection()` 在同一会话锁内比较修订号并写入，冲突抛 `RevisionMismatchException`。 |
| 模型原子更新 | `updateModel()` 拒绝空白模型；会话不存在时返回 empty；读取、替换和原子写入在同一会话锁内完成。 |

## 注意事项

- 列表与历史读取会跳过损坏的元数据文件和末尾残缺的历史行，不抛异常。
- Windows 上创建符号链接需要权限；相关测试在无权限时跳过。
- `SessionStore` 的权限与模型更新默认抛 `UnsupportedOperationException`；自定义实现若用于这些能力，必须覆写对应方法。

## 源码路径

`service/agent-service-server/src/main/java/com/openjiuwen/service/server/session/`
