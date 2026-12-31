# jiuwenswarm-ee

本目录是官方部署工具 + 本地一键入口 `dev.sh`：在本机打包，增量同步到服务器，启动并刷新一个 K8s namespace。

## 一、源码启动

### 1. 准备

**本机**：Bash、SSH/scp、tar、JDK 21、Maven、npm，以及 6 个源码仓：

| 配置变量 | 仓库 | 分支 | 类型 |
|---|---|---|---|
| `SWARM_SRC` | https://gitcode.com/openJiuwen/jiuwenswarm.git | `develop` | Python |
| `GATEWAY_SRC` | https://gitcode.com/openJiuwen/agent-gateway.git | `develop` | Python |
| `RUNTIME_SRC` | https://gitcode.com/openJiuwen/agent-runtime.git | `develop` | Python |
| `CORE_SRC` | https://gitcode.com/openJiuwen/agent-core.git | `develop` | Python |
| `JAVA_CORE_SRC` | https://gitcode.com/openJiuwen/agent-core-java.git | `develop` | Java |
| `JAVA_RUNTIME_SRC` | https://gitcode.com/openJiuwen/agent-runtime-java.git | `feat-workswarm` | Java |

**服务器**（开发/测试环境通常已就绪）：Ready K8s、业务镜像、基础服务（nfs/mariadb/minio），以及含 JDK 21 的 `jiuwenswarm-java21-jre:local`（可用 `ctr -n k8s.io images ls` 检查，或在 `dev.conf` 用 `AGENTSERVER_IMAGE` 指定其他镜像）。`MODE=dev` 使用 hostPath，因此 `REMOTE_DIR`、`CODE_ROOT` 必须在 Pod 所在节点可见。

本脚本不安装 K8s，也不上传/导入镜像。

**Maven 镜像源（国内网络必配）**：`dev.sh up` 在本机执行 `mvn` 打包 `agent-service-server` 时，直连 Maven 中央仓库（Cloudflare CDN）在国内可能长时间挂起、无下载无 CPU 进展（实测卡死 30+ 分钟）。本机已切换到阿里云公共镜像，配置在 `~/.m2/settings.xml`（Windows 为 `C:\Users\<用户名>\.m2\settings.xml`，属用户级全局配置，不入 Git）：

```xml
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <mirrors>
    <mirror>
      <id>aliyun-public</id>
      <name>Aliyun Public Mirror</name>
      <url>https://maven.aliyun.com/repository/public</url>
      <mirrorOf>central</mirrorOf>
    </mirror>
  </mirrors>
</settings>
```

`mirrorOf` 仅设为 `central`，只代理中央仓库，不影响 `pom.xml` / 其他 `settings.xml` 里配置的公司内网仓库。换新机器时按上述内容配置即可。

### 2. 首次部署

**多用户并发分工**

同一台服务器上多个开发各用不同 `NS` 时，只需把「部署工具上传」与「各 NS 部署」分开：

- **管理员**仅在官方部署脚本升级时执行 `bash dev.sh tool up`，把工具包统一上传到 `$REMOTE_DIR/jiuwenswarm-ee`；命令在服务端持 `$REMOTE_DIR/.tool.lock`（`flock`）互斥锁。

- **开发**自行执行 `bash dev.sh up` 完成本 NS 全流程（含 `deploy.sh`），写的是各自 `$CODE_BASE/<NS>/`、`.env.<NS>`、`.sync_state/<NS>/`、`conf/<NS>/`、`config/<NS>/`，互不重叠；各自 `dev.conf` 中的 `AGENTSERVER_IMAGE` / `JAVA_JAR_NAME` 仍然生效。执行官方 `deploy.sh` 时也共用同一把 `.tool.lock`，避免与管理员工具上传交叉。

- **必须在各自 `dev.conf` 固定不同的 `WEB_NODE_PORT` / `MANAGER_WEB_NODE_PORT`**（例如 dev-e 用 `30005`/`30006`，dev-f 用 `30007`/`30008`），否则自动分配 NodePort 会因集群级唯一端口产生竞态。留空时仍沿用自动分配并复用本 NS 现有端口。

- 多用户同时传源码时建议保持默认 `PARALLEL=2`，避免触发服务端 SSH 并发限制。


#### 步骤1：编辑 `dev.conf`

```bash
cd agent-runtime-java/deploy/jiuwenswarm-ee
cp dev.conf.example dev.conf
```

编辑 `dev.conf`，必填项如下（完整可选项见 `dev.conf.example`）：

```bash
SERVER_IP=<服务器IP>
SSH_PASS=<SSH密码>
NS=<未占用的namespace>                  # 先去服务器执行 kubectl get pods -A -o wide 查重
WEB_NODE_PORT=<未占用的NodePort>        # 多用户同服务器时须固定不同端口，如 30007；单用户可留空自动分配
MANAGER_WEB_NODE_PORT=<未占用的NodePort> # 同上，如 30008

SWARM_SRC=<本机源码根目录>\jiuwenswarm
GATEWAY_SRC=<本机源码根目录>\agent-gateway
RUNTIME_SRC=<本机源码根目录>\agent-runtime
CORE_SRC=<本机源码根目录>\agent-core
JAVA_CORE_SRC=<本机源码根目录>\agent-core-java
JAVA_RUNTIME_SRC=<本机源码根目录>\agent-runtime-java

SEED=1                          # 1=播种，0=不播种；播种时再填 SEED_API_BASE / SEED_API_KEY
```
#### 步骤2：首次部署按顺序执行
部署工具由管理员统一上传一次，其余由开发自行完成：

```bash
# 1. [开发不用操作] 管理员：上传官方部署工具（一次即可，后续工具版本升级时重跑）
# bash dev.sh tool up

# 2. 开发：构建、渲染本 NS 配置、上传源码并拉起 K8s 服务
bash dev.sh up

# 3. 开发：查看 Pod 和 NodePort
bash dev.sh status        

# 4.打开网站
# 用户面：`https://<服务器IP>:<WEB_NODE_PORT>/`   （user1/user1）
# 管理面：`http://<服务器IP>:<MANAGER_WEB_NODE_PORT>/` （admin/admin）
```

`bash dev.sh up` 依次做：

```
按需构建前端 dist 和 Java jar 
→ 渲染本 NS 的 `.env.<NS>` 与模型兜底配置 
→ 执行官方 `deploy.sh up` / `manager up` / `up runtime` 创建或刷新 K8s 资源 
→ 增量上传 Python 仓、dist、jar 
→ 重启实际变化的组件并下发 `config_sync` 
→ `SEED=1` 时幂等播种（含集群配置版本发布与下发网关，避免新 NS 页面模型为空）。
它不上传部署工具，工具包更新统一由管理员 `tool up` 完成。
```


### 3. 日常更新

#### 3.1 本地源码修改更新远程

在 `deploy/jiuwenswarm-ee` 目录执行，按改了什么选命令：

| 改了什么 | 命令 |
|---|---|
| Python 源码（4 个仓） | `bash dev.sh up --only python` |
| 前端源码（web） | `bash dev.sh up --only dist` |
| Java 源码 | `bash dev.sh up --only jar` |
| 本 NS 的 `.env.<NS>`、端口、Java 镜像、模板/K8s 清单 | `bash dev.sh up --only env`（`deploy` 为兼容别名） |
| 多项组合，如 Python + 前端 | `bash dev.sh up --only python,dist` |
| 首次部署、混合修改或不确定 | `bash dev.sh up` |
| 官方部署脚本本身升级 | `bash dev.sh tool up`（管理员执行，一次即可） |


**参数**：

| 参数 | 作用 |
|---|---|
| `--skip-build` | 复用本机现有 dist/jar，只同步和生效；源码改了但未重新构建时不能用 |
| `--force-build` | 强制重新执行 npm/Maven；不能与 `--skip-build` 同用 |
| `--force` | 强制全量上传所选范围并重启对应组件；不重新构建，也不清理远端多余文件 |
| `-j, --parallel <N>` | 并发路数（1~16，默认 2；同时用于多仓同步和 jar/全量源码分片并发，公网单流限速时可加大） |
| `--ns <NS>` | 临时指定 namespace，其他参数仍读 `dev.conf` |

- 脚本只重启源码实际变化的组件；数据库、PVC 和 `default` 中的 MariaDB/MinIO/NFS 不会清空。即使 `SEED=1`，`--only python/dist/jar` 也不会重复播种。

- 前端和 jar 按构建输入的内容指纹决定是否重建，无变化且产物存在就跳过；缓存在本机 `.dev-build-cache/`（不入 Git、不同步服务器），首次运行会建立缓存，之后才能跳过。

- 传输策略：默认最多 2 个源码仓/dist 同时同步（`-j/--parallel` 或 `dev.conf` 的 `PARALLEL` 可调 1~16）。单个仓的增量同步走单连接 `tar+gzip` 流式管道；全量同步（首次或 `--force`）与 ≥2MB 的 jar 按并发路数边压缩/切片边分片并发上传，逐片 SHA256 校验后远端合并解包或校验替换——jar 合并校验通过才原子覆盖旧包并更新 `SHA256SUMS.txt`，失败时旧包保持不变。小路数（`PARALLEL=1`）或小于 2MB 的 jar 仍走单连接流式并显示进度条。同步状态按仓记录在服务器 `$REMOTE_DIR/.sync_state/<NS>/` 下。

####  3.2 Java 包名变化
默认按 `agent-runtime-java/pom.xml` 的 `<revision>` 推导 `agent-service-server-<revision>.jar`，并自动注入部署模板。若改了 Maven `artifactId`/`finalName`，在 `dev.conf` 加 `JAVA_JAR_NAME=<新文件名>`（只能填文件名，不带路径），然后：

```bash
bash dev.sh up --only jar,deploy   # deploy 等价于 env，渲染本 NS 配置并应用官方 deploy.sh
```
####  3.3 自己传 jar 到服务器后如何重启 Pod
jar 文件名不变、直接覆盖原文件时，不用改 `.env.<NS>`，也不用重跑 `deploy.sh`。

把新 jar 传到 `$CODE_BASE/`（默认 `$REMOTE_DIR/code/<NS>/`，`CODE_ROOT` 非空时为 `<CODE_ROOT>/<NS>/`）覆盖原文件后，在服务器上执行：

```bash
cd "$CODE_BASE"
sha256sum agent-service-server-0.1.6.jar > SHA256SUMS.txt   # 更新SHA256SUMS
sha256sum -c SHA256SUMS.txt
kubectl -n "$NS" delete pod -l jiuwenswarm-component=agentserver --wait=false 
kubectl -n "$NS" get pods -l jiuwenswarm-component=agentserver -o wide
```

仅覆盖 jar 文件不会生效：jar 通过 hostPath 挂进容器且被 JVM 持有，动态 Java Pod 由 runtime 创建（无 Deployment/StatefulSet 控制器），必须删掉让 runtime 按新 jar 重建；`dev.sh` 的 `restart_dynamic_java` 也是这个动作。重建会中断活动会话，确认新 Pod 为 `2/2 Running` 即可。



### 4. 检查与排障

```bash
bash dev.sh status                              # 本地看 Pod 与 NodePort

kubectl get pods -A -o wide						# 查看所有的namespace
kubectl -n <NS> get pods -o wide                # 服务器上查看
kubectl get svc -n <NS> 						# 查看指定 namespace 的 Service 与 NodePort
kubectl -n <NS> describe pod <POD>
kubectl -n <NS> logs <POD> --previous
kubectl -n <NS> get pods -l jiuwenswarm-component=agentserver   # 动态 Java Pod
```

Java 更新后确认动态 Pod 已重建且为 `2/2 Running`，并核对服务器 `$CODE_ROOT/$NS/` 下 jar 与 `SHA256SUMS.txt` 一致。

注意：

- 固定组件滚动重启；动态 Java Pod 重建会中断其上的活动会话，建议低峰期更新。
- 远端被手工改过的文件，普通增量同步不会纠正，用对应范围的 `--force` 覆盖；同步也不会删除远端多余文件，删除/重命名源码文件需人工检查旧文件是否仍被加载。
- 只改 `$REMOTE_DIR/config/$NS/agentserver-config.yaml` 时，需重建动态 Java Pod 才会重新读取。

**禁止在服务器手工裸跑 `deploy.sh`。** 渲染产物已按 namespace 隔离到 `$DEPLOY_DIR/conf/<NS>/`，共享 `conf/` 根目录现在是空的，裸跑会默认写回根目录并拿到另一套环境的产物，导致跨 namespace 串环境。必须手工跑时带：

```bash
DEPLOY_CONF_DIR=/opt/huawei/easyLink/jiuwenswarm-ee/conf/<NS> DEPLOY_ENV_FILE=/opt/huawei/easyLink/.env.<NS> ./deploy.sh -n <NS> up
```

通过 `bash dev.sh up`（含 `env` 范围）调用会自动带上这两个变量，无需手工指定。

### 5. 远程服务器目录

以 `REMOTE_DIR=/opt/huawei/easyLink`、`NS=dev-e` 为例：

```text
/opt/huawei/easyLink/
├── .env.dev-e                               # 本 namespace 的部署配置
├── .tool.lock                               # 工具上传与 deploy.sh 执行的服务端互斥锁
├── config/dev-e/agentserver-config.yaml     # Java 模型兜底配置
├── .sync_state/dev-e/                       # 增量同步指纹
├── code/dev-e/                              # 源码与 jar
│   ├── jiuwenswarm/  agent-gateway/  agent-runtime/  agent-core/
│   ├── agent-service-server-<revision>.jar
│   └── SHA256SUMS.txt
└── jiuwenswarm-ee/                          # 官方部署工具
    ├── deploy.sh
    ├── templates/
    ├── k8s_seed.py
    └── conf/dev-e/                       # 渲染后的部署清单
```

`REMOTE_DIR` 填部署根目录，不要带 `jiuwenswarm-ee`，否则会出现重复的 `jiuwenswarm-ee/jiuwenswarm-ee`。模板中的 `<<CODE_BASE>>`、`<<REMOTE_DIR>>`、`<<JAVA_JAR_NAME>>` 会自动适配路径。

## 二、镜像启动

功能待完善....
