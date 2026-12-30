#!/usr/bin/env bash
[ -n "${_DEPLOY_GLOBAL_VARS_SH:-}" ] && return 0
_DEPLOY_GLOBAL_VARS_SH=1

# global_vars.sh —— 全局变量与默认配置
# SCRIPT_DIR 由入口 deploy.sh 定义；独立 source 时自行推导
SCRIPT_DIR="${SCRIPT_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)}"
# 目录可经进程环境变量重定向（程序化调用场景：共享只读工具树 + 每任务独立的
# conf/临时目录/.env.custom，见 README「程序化调用」一节）；命令行交互使用无需设置
CONF_DIR="${DEPLOY_CONF_DIR:-$SCRIPT_DIR/conf}"
TEMPLATE_DIR="${DEPLOY_TEMPLATE_DIR:-$SCRIPT_DIR/templates}"
CUSTOM_ENV_FILE="${DEPLOY_ENV_FILE:-$SCRIPT_DIR/.env.custom}"

# ---------- 组件清单 ----------

# 全部组件的规范依赖序（up 按此序排列；down 倒序）。
# secret 必须在最前：基础服务与产品组件的密码统一经 jiuwenswarm-secret-configmap 注入；
# nfs 紧随其后：k8s 形态下 mariadb/mysql/postgresql/minio/agentserver 的数据卷直连挂载 NFS
ALL_COMPONENTS=(secret nfs nfs-sc mariadb mysql postgresql minio redis loki otel observability agent-memory runtime agentserver gateway web-server web identity manager-server manager-web)

AGENT_MEMORY_KEY_CLAIM="agent-memory-keys-jiuwenswarm-agent-memory-0"

# loki → otel → observability 在产品进程之前（仅 OBSERVABILITY_ENABLED=true 时由
# filter_targets_by_observability 保留；默认 false 跳过整套观测栈）。
# observability 镜像未填时即便开关为 true，默认 up 也只跳过界面，loki/otel 仍拉起。
# 用户面 web/web-server 由 manager 组部署。
UP_TARGETS=(secret redis loki otel observability agentserver gateway)
MANAGER_TARGETS=(web-server web identity manager-server manager-web) # manager 组（用户面 + 管理套件）


# 镜像名变量清单，与 templates/ 下 <<XXX_IMAGE>> 占位符一一对应
# OBSERVABILITY_IMAGE 无默认值，不放进 IMAGE_VARS（否则每次 up 都会因空值失败）。
# 只在显式部署 observability 时校验，见 filter_targets_by_observability。
IMAGE_VARS=(AGENTSERVER_IMAGE GATEWAY_IMAGE WEB_IMAGE IDENTITY_IMAGE MANAGER_SERVER_IMAGE MANAGER_WEB_IMAGE MARIADB_IMAGE MYSQL_IMAGE POSTGRESQL_IMAGE REDIS_IMAGE MINIO_IMAGE NFS_IMAGE NFS_SC_IMAGE OTEL_IMAGE LOKI_IMAGE)

# 副本数变量清单，与 templates/ 下 <<XXX_REPLICAS>> 占位符一一对应
REPLICAS_VARS=(AGENT_SERVER_REPLICAS GATEWAY_REPLICAS WEB_REPLICAS IDENTITY_REPLICAS MANAGER_SERVER_REPLICAS MANAGER_WEB_REPLICAS AGENT_RUNTIME_REPLICAS)

# 允许留空的变量（render_component_files 消费：留空时占位符独占行整行删除）
# - StorageClass 未配置时使用集群默认动态供给
# - OBS_PUBLIC_BASE_URL/OBS_REGION/OBS_SECURE：外部 OBS 选填项（内置 MinIO 时强制派生/忽略）
# - REDIS_USER：留空 = 外挂 Redis 使用 default 用户（内置模式由 resolve_redis_vars 派生 jiuwenswarm）
# - IDENTITY_SSO_* / IDENTITY_FEDERATION_*：企业认证配置可留空
# - GATEWAY_AGENT_CLIENT_MODE / GATEWAY_RUNTIME_MANAGER_URL / AGENTSERVER_POD_DNS_LIST：
#   三模式派生变量（routing 注入，off/full 留空 → 对应 env 行删除）
# - IMPORT_LOCAL_ALLOWED_DOWNLOAD_HOSTS / TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS：
#   预置 Skill URL / 远程 ZIP 下载白名单（留空 → ConfigMap 行删除，走 AgentServer 代码默认）
# - TEAM_SKILLS_HUB_BASE_URL：TeamSkills Hub 基址（留空 → 行删除，走代码默认
#   https://swarmskills.openjiuwen.com；填写 → 注入 gateway/agentserver/manager-server）
# - AGENT_SERVER_REACT_MAX_ITER：主 Agent 一轮调用的模型往返上限
#   （留空 → ConfigMap 行删除，生成配置不写 react.max_iterations，与个人版一样不限制）
# - AGENT_EXTRA_TOOLS：自定义工具扩展模块路径（分号分隔，每模块须暴露 register_tools() 工厂；
#   留空 → ConfigMap 行删除，走 AgentServer 代码默认不挂载）
# - AGENT_EXTRA_MODEL_CLIENTS：自定义模型客户端源码文件名（逗号分隔，不带 .py，须为合法
#   Python 标识符；留空 → ConfigMap 行删除，不加载自定义模型客户端）
# - AGENT_EXTRA_RAILS：自定义 Rail 扩展模块路径（分号分隔，每模块须暴露 register_rails() 工厂；
#   留空 → ConfigMap 行删除，会话装配不挂载自定义 Rail）
# 格式校验与"允许留空"解耦（用户名/URL 不该按 DNS subdomain 误校验）：
# StorageClass 见 STORAGE_CLASS_VARS（check_storage_class_vars）；其余选填项见 check_optional_vars
OPTIONAL_VARS=(
    DATA_STORAGE_CLASS WORKSPACE_STORAGE_CLASS OBS_PUBLIC_BASE_URL OBS_REGION OBS_SECURE REDIS_USER
    GATEWAY_PG_SCHEMA WEB_PG_SCHEMA RUNTIME_PG_SCHEMA IDENTITY_PG_SCHEMA MANAGER_PG_SCHEMA
    IDENTITY_SSO_SERVER_URL IDENTITY_SSO_LOGIN_CLIENT_ID IDENTITY_SSO_TOKEN_AUDIENCE
    IDENTITY_FEDERATION_CONFIG_FILE WEB_NODE_PORT WEB_TLS_HOSTS
    GATEWAY_AGENT_CLIENT_MODE GATEWAY_RUNTIME_MANAGER_URL AGENTSERVER_POD_DNS_LIST
    IMPORT_LOCAL_ALLOWED_DOWNLOAD_HOSTS TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS
    TEAM_SKILLS_HUB_BASE_URL
    AGENT_SERVER_REACT_MAX_ITER
    AGENT_EXTRA_TOOLS AGENT_EXTRA_MODEL_CLIENTS AGENT_EXTRA_RAILS
    CURRENT_NODE_NAME
)

# StorageClass 变量：check_storage_class_vars 做 DNS subdomain 规范校验（留空由 resolve_storage_class_vars 在 up 时解析）
STORAGE_CLASS_VARS=(DATA_STORAGE_CLASS WORKSPACE_STORAGE_CLASS)

# 运行依赖清单（check_dependency 按 CLUSTER_TYPE 选用；kubectl --raw 需 ≥1.20）
DEPS_OPENSHIFT=(curl yq jq)  # 未提供 TOKEN 时，check_dependency 另行检查 oc
DEPS_K8S=(yq kubectl)

# ---------- 部署变量默认值 ----------
# DEPLOY_VARS 提供通用默认值；可被 .env.custom 覆盖
WEB_SERVER_DEFAULT_DB_PASSWORD="JiuwenReadonly@123"
declare -A DEPLOY_VARS=(
    ["WEB_SERVER_IMAGE"]=""
    ["WEB_SERVER_REPLICAS"]="1"
    # ----- 通用（双形态） -----
    ["NAMESPACE"]="default"
    ["RENDER_ONLY"]="false"
    ["CLUSTER_TYPE"]="openshift"         # 由 check_cluster_type_var 自动判断（探测 config.openshift.io API）：openshift|k8s；探测失败时兜底此默认
    ["CLUSTER_API_SERVER"]=""            # openshift 形态必填（http(s) URL），留空自动探测（oc/kubeconfig）；k8s 形态走 kubeconfig，留空
    ["CLUSTER_API_INSECURE"]="true"      # openshift 形态 curl 是否 -k：自签/内网 CA 不在信任库保持 true（默认）；false 须系统 CA 可验证服务端证书
    ["BASE_SVC_NS"]=""                   # 基础服务所在 ns
    # 管理面所在 ns 与其服务对产品面的暴露地址：MANAGER_PLANE_NS 由 manager-server
    # 程序化部署注入（其所在 pod ns）；CLI 单 ns 全量部署留空——identity/manager-server
    # 与产品面同 ns，用同 ns 短名（下列默认值）。跨 ns 时 resolve_manager_plane_urls
    # 自动改写为 <svc>.<ns>（web / web-server 的 IDP/manager 上游地址）。
    ["MANAGER_PLANE_NS"]=""
    ["IDENTITY_SVC_URL"]="http://jiuwenswarm-identity:8770"
    ["MANAGER_SVC_URL"]="http://jiuwenswarm-manager-server:8765"
     ["DATA_STORAGE_CLASS"]=""
    ["WORKSPACE_STORAGE_CLASS"]=""

    ["MARIADB_ROOT_PASSWORD"]="Root@123456"
    ["MYSQL_ROOT_PASSWORD"]="Root@123456"
    ["POSTGRES_PASSWORD"]="Root@123456"
    ["MINIO_ROOT_USER"]="minioadmin"
    ["MINIO_ROOT_PASSWORD"]="Minio@123456"

    ["DB_TYPE"]="mariadb"                # 数据库类型：mariadb | mysql | postgresql
    ["DB_HOST"]=""
    ["DB_PORT"]=""                       # 留空按 DB_TYPE 取默认（3306/5432）；外部数据库填写对应端口
    ["DB_USER"]=""                       # 留空按 DB_TYPE 取默认（root/postgres）；外部数据库填写对应用户
    ["DB_PASSWORD"]=""                   # 外部数据库统一密码；留空时内置模式按 DB_TYPE 取 ROOT_PASSWORD，外置模式两者均空报错
    ["ENABLE_EXTERNAL_DB"]="false"

    # 分库配置：
    #   <MODULE>_DB_NAME 未设 → mysql/mariadb: <module>_<NAMESPACE>；postgresql: <module>
    #   <MODULE>_PG_SCHEMA 未设 → postgresql 下取 NAMESPACE（仅 pg 生效）
    #   <MODULE>_DB_USER/PASSWORD 未设 → 继承 DB_USER / DB_ROOT_PASSWORD
    ["GATEWAY_DB_NAME"]=""
    ["WEB_DB_NAME"]=""
    ["RUNTIME_DB_NAME"]=""
    ["IDENTITY_DB_NAME"]=""
    ["MANAGER_DB_NAME"]=""
    ["GATEWAY_PG_SCHEMA"]=""
    ["WEB_PG_SCHEMA"]=""
    ["RUNTIME_PG_SCHEMA"]=""
    ["IDENTITY_PG_SCHEMA"]=""
    ["MANAGER_PG_SCHEMA"]=""
    ["GATEWAY_DB_USER"]=""
    ["GATEWAY_DB_PASSWORD"]=""
    ["WEB_DB_USER"]=""
    ["WEB_DB_PASSWORD"]=""
    ["RUNTIME_DB_USER"]=""
    ["RUNTIME_DB_PASSWORD"]=""
    ["IDENTITY_DB_USER"]=""
    ["IDENTITY_DB_PASSWORD"]=""
    ["MANAGER_DB_USER"]=""
    ["MANAGER_DB_PASSWORD"]=""
    ["WEB_SERVER_DB_USER"]=""
    ["WEB_SERVER_DB_PASSWORD"]="$WEB_SERVER_DEFAULT_DB_PASSWORD"

    ["REDIS_USER"]=""                    # 留空 = default 用户（外挂 Redis 场景）；内置 Redis 由 resolve_redis_vars 派生 jiuwenswarm
    ["REDIS_PASSWORD"]="Root@123456"
    # Redis 部署形态与连接：REDIS_HOST 空=内置 Redis（地址自动派生）；填写=外部 Redis
    ["REDIS_MODE"]="standalone"          # standalone | cluster（cluster 仅影响外挂连接 URL 前缀 redis+cluster://）
    ["REDIS_HOST"]=""                    # 外部 Redis 服务的连接地址（内置 Redis 时自动 redis.<NAMESPACE>）
    ["REDIS_PORT"]=""                    # 留空按形态取默认（6379）；外部 Redis 填写对应端口
    ["REDIS_KEY_PREFIX"]="jiuwenswarm:"   # gateway/agentserver/manager-server 的 Redis 键统一前缀
    ["ENABLE_EXTERNAL_REDIS"]="false"

    # 对象存储：是否内置 MinIO 仅由 OBS_URL 是否为空唯一决定，与其余变量无关
    # 内置（OBS_URL 空）：地址/SECURE/REGION 强制派生，AK/SK 强制取 MinIO root（其他变量填了也会被忽略）
    # 外部（OBS_URL 填写）：地址原样使用，BUCKET/AK/SK 必填，SECURE/REGION 按需填写
    ["OBS_URL"]=""                       # 空=内置 MinIO；填写=外部 OBS/S3 兼容服务接入地址
    ["OBS_BUCKET"]="jiuwenswarm"          # 业务存储桶名称
    ["OBS_PUBLIC_BASE_URL"]=""           # 对象存储公网预览域名（可选，浏览器直读场景）
    ["OBS_ACCESS_KEY"]=""                # 内置：忽略（自动取 MINIO_ROOT_USER）；外部：AccessKey（必填）
    ["OBS_SECRET_KEY"]=""                # 内置：忽略（自动取 MINIO_ROOT_PASSWORD）；外部：SecretKey（必填）
    ["OBS_SECURE"]=""                    # 内置：忽略（强制 false）；外部：true/false（留空默认 false）
    ["OBS_REGION"]=""                    # 内置：忽略（强制 default）；外部：区域标识（留空则由 SDK 决定）
    ["ENABLE_EXTERNAL_OBS"]="false"
    # 技能上传包保留天数：manager 与 AgentServer 必须同值，默认 7，最小 1（非法值回落 7）
    ["SKILL_UPLOAD_RETENTION_DAYS"]="7"

    # 企业统一认证（双形态通用，k8s / openshift 均生效）
    ["IDENTITY_SSO_SERVER_URL"]=""
    ["IDENTITY_SSO_LOGIN_CLIENT_ID"]=""
    ["IDENTITY_SSO_TOKEN_AUDIENCE"]=""
    ["IDENTITY_FEDERATION_CONFIG_FILE"]=""
    # 用户空间配额特性开关（双形态通用：Manager / Gateway / AgentServer / User Web / Manager Web 共用）
    ["WORKSPACE_QUOTA_ENABLED"]="true"

    # NFS 存储数据源（双形态通用：k8s 直连挂载与 nfs-sc 供给组件共用）
    # NFS_SERVER_ADDR：k8s 形态留空=内置 NFS server（./deploy.sh up nfs）；
    #   openshift 形态部署 nfs-sc（./deploy.sh up nfs）时必填外挂地址（内置 NFS server 仅 k8s 形态支持）
    ["NFS_SERVER_ADDR"]=""
    ["NFS_SHARE_PATH"]="/"               # NFS v4 导出根（伪根）下的共享根，须绝对路径
    # NFS 存储供给组件 nfs-sc（双形态通用）：提供标准 StorageClass，业务 PVC 动态申领 NFS 子目录
    ["NFS_SC_NAME"]="jiuwenswarm-storage"        # 生成的 StorageClass 名（可被 DATA_STORAGE_CLASS/WORKSPACE_STORAGE_CLASS 引用）
    ["NFS_SC_DNAME"]="nfs-provisioner"   # 供给组件资源名（=PROVISIONER_NAME）
    ["NFS_SC_IMAGE"]="registry.k8s.io/sig-storage/nfs-subdir-external-provisioner:v4.0.2"
    # manager-server 程序化部署凭证（双形态通用，自动创建两形态均支持）：
    # - k8s 形态：kubeconfig Secret（来自部署机 $KUBECONFIG / ~/.kube/config，键名 kubeconfig）
    # - openshift 形态：token Secret（取 MANAGER_DEPLOY_TOKEN_FILE 或本机 oc whoami -t，键名 token）
    # 非空时渲染后处理向 manager-server.yaml 注入 Secret 卷 + env（按形态注入
    # MANAGER_DEPLOY_KUBECONFIG / MANAGER_DEPLOY_TOKEN / MANAGER_DEPLOY_API_SERVER），
    # 供 manager-server「管理面启动部署」功能以子进程代跑 deploy.sh（凭证仅传部署
    # 子进程，manager-server SA 自身保持零集群 RBAC）。已存在不覆盖；down 不回收。
    # 管理面「直接启动部署」功能总开关：false 时关闭部署实例功能——不创建部署凭证
    # Secret、不注入凭证卷/env（manager-server 零集群 RBAC，部署 API 任务 validate
    # 阶段返回明确 403）；下方凭证名配置被忽略，存量凭证 Secret 不受影响（down 时
    # 按名回收）
    ["MANAGER_DEPLOY_ENABLED"]="true"
    # 管理面默认运行时模板导入开关：true（默认）时 up 成功后将 conf/agentserver.json
    # 直连写入管理面 DB（幂等）；false 时跳过，改由管理台手动导入
    ["MANAGER_RUNTIME_DEFAULTS_ENABLED"]="true"
    # 默认开（开箱即用）：manager up 自动从部署机 kubeconfig 创建同名 Secret 并注入；
    # 显式置空（MANAGER_DEPLOY_KUBECONFIG_SECRET=）可禁用（回落 pod SA，零 RBAC）
    ["MANAGER_DEPLOY_KUBECONFIG_SECRET"]="manager-deploy-kubeconfig"
    # manager-server 程序化部署凭证（openshift 形态）：token 所在 Secret 名，留空取默认名
    ["MANAGER_DEPLOY_TOKEN_SECRET"]=""   # 默认 manager-deploy-token；键名 token
    ["MANAGER_DEPLOY_TOKEN_FILE"]=""     # 自动创建 Secret 的 token 来源文件；留空则尝试 oc whoami -t

    ["AGENT_SERVER_REACT_MAX_ITER"]=""   # 留空=不注入，主 Agent 不限制轮次；正整数=上限
    ["AGENT_EXTRA_TOOLS"]=""             # 留空=不注入，AgentServer 不挂载自定义工具扩展；分号分隔模块路径
    ["AGENT_EXTRA_MODEL_CLIENTS"]=""     # 留空=不注入，不加载自定义模型客户端；逗号分隔源码文件名
    ["AGENT_EXTRA_RAILS"]=""             # 留空=不注入，会话装配不挂载自定义 Rail；分号分隔模块路径
    ["AGENT_SERVER_REPLICAS"]="1"
    ["GATEWAY_REPLICAS"]="1"
    ["WEB_REPLICAS"]="1"
    ["IDENTITY_REPLICAS"]="1"
    ["MANAGER_SERVER_REPLICAS"]="1"
    ["MANAGER_WEB_REPLICAS"]="1"
    ["AGENT_RUNTIME_REPLICAS"]="1"

    # agent-runtime 三模式部署形态（routing | off | full），默认 full
    ["AGENT_RUNTIME_DEPLOY_MODE"]="full"
    ["JIUWENSWARM_LINK_MTLS_MODE"]="off"
    ["AGENT_RUNTIME_LINK_MTLS_SYNC_SIDECAR"]="off"
    ["AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN"]="cluster.local"
    ["LINK_DB_CONNECT_HOST"]=""
    # 沙箱镜像（SANDBOX_TYPE=jiuwenbox 时必填；off/kata 不需要）
    ["JIUWENBOX_IMAGE"]=""
    # jiuwenbox 沙箱监听端口（与 ee 部署约定一致）
    ["JIUWENBOX_PORT"]="8321"
    # 禁 EVAL 兼容模式（on 与历史行为一致；客户 Redis 禁用 EVAL 时设 off）
    ["AGENT_RUNTIME_REDIS_LUA"]="off"
    ["SANDBOX_TYPE"]=""                    # 留空按 CLUSTER_TYPE 派生（k8s→jiuwenbox、openshift→off）
    # 预置 Skill URL / 远程导入下载白名单（逗号分隔）；留空不注入，走 AgentServer 代码默认
    ["IMPORT_LOCAL_ALLOWED_DOWNLOAD_HOSTS"]=""
    ["TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS"]=""
    # TeamSkills Hub 基址；留空不注入，走代码默认 https://swarmskills.openjiuwen.com
    ["TEAM_SKILLS_HUB_BASE_URL"]=""

    ["MARIADB_IMAGE"]="mariadb:11.8"
    ["MYSQL_IMAGE"]="mysql:8.0"
    ["POSTGRESQL_IMAGE"]="postgres:16"
    ["REDIS_IMAGE"]="redis:7-alpine"
    ["MINIO_IMAGE"]="quay.io/minio/minio:RELEASE.2025-04-22T22-12-26Z"
    # 审计日志：Collector / Loki 用公共镜像；观测界面镜像由流水线构建后写入 .env.custom
    ["OTEL_IMAGE"]="otel/opentelemetry-collector-contrib:0.104.0"
    ["LOKI_IMAGE"]="grafana/loki:3.0.0"
    ["AGENT_MEMORY_IMAGE"]=""
    ["AGENT_MEMORY_STORAGE_SIZE"]="4Gi"
    ["OBSERVABILITY_IMAGE"]=""
    ["OTEL_NAME"]="jiuwenswarm-otel-collector"
    ["LOKI_NAME"]="jiuwenswarm-loki"
    ["OBSERVABILITY_NAME"]="jiuwenswarm-observability"
    ["LOKI_STORAGE_SIZE"]="4Gi"
    ["LOKI_URL"]=""
    ["LOKI_OTLP_ENDPOINT"]=""
    # 观测栈默认关闭：须在 .env.custom 显式 OBSERVABILITY_ENABLED=true 才部署
    # loki/otel/observability，并派生 Gateway/AgentServer 的 OTEL_ENABLED。
    ["OTEL_ENABLED"]="false"
    ["OTEL_EXPORTER_OTLP_ENDPOINT"]=""
    ["OBSERVABILITY_NODE_PORT"]=""
    ["OBSERVABILITY_ENABLED"]="false"
    ["ENABLE_EXTERNAL_OTEL"]="false"
    ["ENABLE_EXTERNAL_LOKI"]="false"


    # ⛔⛔⛔ k8s 形态专属配置区（本行以下、直至文末「到此结束」标记）            ⛔⛔⛔
    # ⛔⛔⛔ 仅 CLUSTER_TYPE=k8s 生效；openshift 形态部署时，本区变量整段不生效 ⛔⛔⛔
    # ⛔⛔⛔ 新增【通用】配置严禁写入本区：请加到上方通用区                      ⛔⛔⛔
    # 存储挂载模式（k8s 形态）：sc=PVC + StorageClass 动态供给（默认，与 openshift 形态一致）
    #                       nfs=数据卷直连挂载 NFS（历史行为，显式选择）
    # 数据源均为 NFS_SERVER_ADDR/NFS_SHARE_PATH（见通用区）；openshift 形态无此变量（恒为 sc 模式）
    ["MOUNT_TYPE"]="sc"
    # NFS 直连挂载：PVC 卷改写为 NFS 直连挂载（数据源 NFS_SERVER_ADDR/NFS_SHARE_PATH 见通用区；仅 MOUNT_TYPE=nfs）
    ["ENABLE_EXTERNAL_NFS"]="false"      # NFS_SERVER_ADDR 空=false（内置 server）／非空=true（外部）
    # 内置 NFS server 组件（./deploy.sh up nfs 部署；默认固定调度到运行部署工具的节点）
    # 命名空间规则与 mariadb 等基础服务一致（部署落 NAMESPACE，消费按 本 ns → default 定位）；
    # hostNetwork 绑定节点 2049 端口，全集群仅能存活一套，推荐 -n default 部署共享实例
    ["NFS_NAME"]="nfs-server"            # 资源名与 Pod label（app=<NFS_NAME>，消费侧按其定位）
    ["NFS_IMAGE"]="ghcr.io/obeone/nfs-server:2.2.2"
    ["NFS_HOST_PATH"]="/data/nfs"        # 部署节点上的数据目录，默认 /data/nfs
    ["NFS_POD_PATH"]="/exports"          # 内置 NFS Pod 内的导出根（hostPath 挂载点）
    # manager-web NodePort Service：外部经 http://<节点IP>:<nodePort> 访问
    ["WEB_TLS_VERIFY"]="true"
    ["WEB_TLS_HOSTS"]=""
    ["WEB_NODE_PORT"]=""
    ["MANAGER_WEB_NODE_PORT"]=""         # 留空=从下方范围自动分配；.env.custom 可固定端口
    ["NODE_PORT_RANGE_START"]="30000"    # 自动分配范围下界
    ["NODE_PORT_RANGE_END"]="32767"      # 自动分配范围上界
    ["MINIO_API_NODE_PORT"]=""           # k8s 形态 minio S3 API NodePort，留空自动分配
    ["MINIO_CONSOLE_NODE_PORT"]=""       # k8s 形态 minio Console NodePort，留空自动分配
    ["MARIADB_NODE_PORT"]=""             # k8s 形态 mariadb NodePort，留空自动分配
    ["MYSQL_NODE_PORT"]=""               # k8s 形态 mysql NodePort，留空自动分配
    ["POSTGRESQL_NODE_PORT"]=""          # k8s 形态 postgresql NodePort，留空自动分配
    # dev 模式：hostPath 挂载宿主机代码调试（MODE=dev 仅 k8s 形态支持；Pod 固定到代码所在节点）
    ["MODE"]="product"                   # product | dev
    ["SWARM_CODE_PATH"]=""                # jiuwenswarm 仓库路径（挂载到 agentserver/web）
    ["GATEWAY_CODE_PATH"]=""             # agent-gateway 仓库路径（挂载到 gateway）
    ["RUNTIME_CODE_PATH"]=""             # agent-runtime 仓库路径（挂载到 runtime/identity/manager-server/manager-web/observability）
    ["CORE_CODE_PATH"]=""                # agent-core 仓库路径（openjiuwen 包挂载到 agentserver/gateway）
    ["PROTOCOL_CODE_PATH"]=""            # agent-protocol 仓库路径（e2a 包挂载到 agentserver/gateway/web-server）
    ["COMPUTER_USE_CODE_PATH"]=""        # computer-use 仓库路径（computer_use* 包挂载到 agentserver）
    ["IS_MOUNT_WEB_CODE"]="false"        # dev 模式下 web 是否挂载代码
    ["IS_MOUNT_MANAGER_WEB_CODE"]="false" # dev 模式下 manager-web 是否挂载代码
    ["IS_MOUNT_OBSERVABILITY_CODE"]="false" # dev 模式下 observability 是否挂载代码
    ["CURRENT_NODE_NAME"]=""             # 代码所在节点；留空=按本机 hostname/IP 自动识别
    # Pod 侧代码路径（按镜像内布局，一般无需修改）
    ["SWARM_POD_CODE_PATH"]="/app/jiuwenswarm"
    ["GATEWAY_POD_CODE_PATH"]="/app/agent-gateway"
    ["GATEWAY_POD_PKG_PATH"]="/usr/local/lib/python3.11/site-packages/agent_gateway"
    ["RUNTIME_POD_CODE_PATH"]="/app/agent-runtime"
    ["RUNTIME_POD_PKG_PATH"]="/usr/local/lib/python3.11/site-packages/openjiuwen_runtime"
    ["CORE_POD_PKG_PATH"]="/usr/local/lib/python3.11/site-packages/openjiuwen"
    ["PROTOCOL_POD_PKG_PATH"]="/usr/local/lib/python3.11/site-packages/e2a"
    # computer-use 是带原生扩展的平台 wheel，uv 按 platlib 安装（实测镜像内 lib64，非 purelib）
    ["COMPUTER_USE_POD_PKG_PATH"]="/usr/local/lib64/python3.11/site-packages"
)
