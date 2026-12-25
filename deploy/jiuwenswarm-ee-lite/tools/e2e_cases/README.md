# e2e 用例开发规范(deploy.sh verify)

本目录是 `./deploy.sh verify` 的**用例集**。框架(本目录 `__init__.py`)负责:
用例发现(自动扫描 `c_*.py`)、阶段顺序与失败跳转、PASS/FAIL/SKIP 打印、
异常兜底。**加用例 = 新增/修改一个 `c_*.py` 里的函数,不改执行器。**

## 快速开始

```python
# 在本包任意 c_*.py 里:
from e2e_cases import e2e_case

@e2e_case(id="binding/my-case",           # 稳定 slug,全包唯一
          title="一句话人读标题",           # verify 输出里显示
          phase="binding",                 # 阶段:contract/infra/binding/e2e
          requires=("infra",))             # 前置阶段;有 FAIL 则本用例 SKIP
def check_my_case(ctx):
    ok, detail = ...                       # 你的断言逻辑
    return ok, detail                      # detail 会打印在结果行尾
```

保存即生效:`./deploy.sh verify` 自动发现并执行;`--list` 枚举全部用例。

## 阶段与失败语义

| 阶段 | 含义 | 前置 |
|---|---|---|
| contract | 上游代码 ↔ 部署工具的强耦合(视图列/语言兜底) | 无 |
| infra | 服务存活、runtime scope 参数 | 无 |
| binding | 管理面绑定落库、用户面可见性 | infra 全 PASS,否则整组 SKIP |
| e2e | WS 准入握手、全链聊天、pod 拉起 | infra+binding 全 PASS,否则整组 SKIP |

- 结果三态:PASS / FAIL / SKIP(SKIP 不计入失败数,退出码只看 FAIL)
- **失败自动转储**:框架不负责用例内部的日志;用例失败时应在 detail 里给出
  足够定位的信息(或自行读取 `run/logs/<服务>.log` 尾部拼进 detail)

## ctx 提供的能力(tools/e2e_cases/context.py)

| 成员 | 说明 |
|---|---|
| `ctx.args.*` | 命令行注入的 urls/db 路径/账号(manager/identity/gateway/runtime/…) |
| `ctx.seed` | seed.env 全量字典(SEED_JID/SEED_BOT/SEED_ORG/并发参数…) |
| `ctx.jid / ctx.bot / ctx.org` | 当前实例链的常用取值 |
| `ctx.admin_token / ctx.user_token` | 预热签发(首次访问自动 mint,缓存复用) |
| `ctx.mint_token(user, pwd)` | 按账号密码签发平台访问令牌 |
| `ctx.get_json(url, token)` | GET + JSON 解析 |
| `ctx.manager_db() / ctx.gateway_db()` | sqlite 连接(直查落库状态) |
| `ctx.ws_headers() / ctx.ws_url(port)` | WS 准入头部(token+新旧 cookie)与地址 |
| `ctx.run_chat(session_id, content, timeout)` | 全链聊天,返回 chat.final 文本 |

## 编写约定

1. **id 必须稳定唯一**(`<阶段>/<主题-slug>`);不要用会变的序号——verify 的
   输出与排查都按 id 定位
2. **断言只报结论与差异**,不在用例里 print 大段日志;需要日志时读
   `run/logs/<服务>.log` 尾部拼进 detail
3. **对上游的强耦合断言**(列集合/表结构/协议字段)集中在 `c_contract.py`,
   契约全文见 `.agents/agent-docs/specs/deploy/S_01_lite-user-plane-view-contract.md`
4. **涉及 LLM 回复的断言**用 `config/mock_llm_replies.json` 的映射规则
   (match→reply,支持 `re:` 正则;每次请求热读,改完即生效),不要在用例里
   硬编码期望回复——用例发"触发串",mock 按映射回固定台词
5. 用例内**禁止**改库/改状态(verify 是只读体检;改状态是 seed/bind 的职责)
