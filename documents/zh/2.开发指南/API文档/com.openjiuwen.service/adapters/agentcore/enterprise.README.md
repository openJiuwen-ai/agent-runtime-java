# adapters.agentcore.enterprise

承载企业版配置解析和 gateway 主数据库访问。配置源从实例绑定关系与模板生成运行时选项，存储层兼容网络数据库和 Lite 版共用的 SQLite 文件。

## 子包

| Package | Description |
| --- | --- |
| [`config`](enterprise/config.README.md) | 配置加载、模板槽位与 gateway 数据库存储。 |

企业版要求可用的 gateway 数据库配置；读取失败时抛出异常，不以默认值静默替代。个人版不打开数据库，继续使用本地配置。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/enterprise/`
