# adapters.agentcore.enterprise.config

按实例绑定和模板槽位加载企业运行配置，并通过 `GatewayStore` 隔离配置解析与数据库实现。

## 子包

| Package | Description |
| --- | --- |
| [`store`](config/store.README.md) | gateway 数据库环境配置、连接池和 JDBC 实现。 |

`EnterpriseConfigResolver` 与 `EffectiveConfigLoader` 面向 `GatewayStore` 接口工作，不要求具体类型为 `JdbcGatewayStore`。装配层可以注入其他实现；无法提供存储的企业配置不能被静默替换为空配置。

## 源码路径

`service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/enterprise/config/`
