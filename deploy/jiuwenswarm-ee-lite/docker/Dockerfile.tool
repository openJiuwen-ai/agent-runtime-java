# jiuwenswarm-ee-lite 全工具镜像:容器启动时从零执行 ./deploy.sh init
# (运行期克隆三仓 → uv venv+sync → 前端构建 → 全栈 → 绑定 → 聊天验证)
#
# 工程 shell 代码在构建期 COPY(始终最新);三仓代码在容器启动时由 init
# 从 gitcode 克隆最新 develop——每次拉起的镜像对应当时的最新仓库代码。
#
# 构建(必须先构建 base):
#   docker build -f docker/Dockerfile.base -t jiuwenswarm-ee-lite-base .
#   docker build -f docker/Dockerfile.tool -t jiuwenswarm-ee-lite:tool .
#
# 运行(容器启动即自动 init,首跑约 10-15 分钟;串行 sync 规避 DNS 抖动):
#   docker run -d --name lite --init \
#     -p 19003:19003 -p 19012:19012 -p 19000:19000 -p 19001:19001 \
#     -p 8770:8770 -p 8765:8765 -p 8091:8091 -p 65501:65501 \
#     --dns 223.5.5.5 --dns 114.114.114.114 \
#     -v lite-run:/opt/jiuwenswarm-ee-lite/run \
#     -v lite-uv-cache:/opt/uv-cache \
#     jiuwenswarm-ee-lite:tool
#   docker logs -f lite        # 观察 init 进度
#   docker exec -it lite bash  # 进入容器
#
# init 失败(网络瞬断)时容器退出:docker start lite 重试即可(幂等重建),
# uv 缓存卷已保留,重跑只补缺失部分。

ARG BASE_IMAGE=jiuwenswarm-ee-lite-base
FROM ${BASE_IMAGE}

WORKDIR /opt/jiuwenswarm-ee-lite
COPY . /opt/jiuwenswarm-ee-lite/
RUN chmod +x deploy.sh *.sh

VOLUME ["/opt/jiuwenswarm-ee-lite/run", "/opt/uv-cache"]
EXPOSE 8770 8765 8091 19000 19001 65501 19003 19012 19013

# 一键初始化到可用状态,成功后常驻待命(服务持续在线;
# agentserver pod 按需拉起/空闲回收)
CMD ["./deploy.sh init && exec sleep infinity"]
