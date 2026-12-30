#!/usr/bin/env python3
# coding: utf-8
"""K8s 模式播种：参考 java-lite 的 seed_instance.py，改用管理面 REST API。

完成链路（幂等，可重复执行）：
  1. admin 登录 identity
  2. 连接已有服务（按 namespace 复用/创建 instance）
  3. 新增模型模板 GLM-5.4（OpenAI 协议；不调用 test-connection，直接创建）
  4. Agent 模板导入当前新建的模型并发布模板版本，再绑定到该实例（pin 到版本）
  5. 绑定运行时模板（service-config-templates）到实例 service-resources 并发布模板版本
  6. 用户和组织选「所有」：把 identity 中全部 active 用户/组织绑定到该实例
  7. 发布并下发集群配置版本（save draft → publish → deploy），把管理面配置同步到网关库

版本说明（对应 manager-web 管理界面）：
  - 集群配置版本：头部版本标签、集群版本管理/下发、Agent 绑定视图依赖 effective_version
  - Agent / 运行时模板版本：模板版本历史、版本组合视图与实例绑定 ref_version pin 依赖

仅依赖 Python3 标准库，服务器无需 httpx。一般由 dev.sh 的 run_seed 调用。
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request


class ApiError(Exception):
    def __init__(self, method, url, status, body):
        super().__init__(f"{method} {url} -> HTTP {status}: {body[:500]}")
        self.status = status
        self.body = body


def request(url, method="GET", data=None, headers=None, timeout=30):
    body = None
    hdrs = dict(headers or {})
    if data is not None:
        if method == "POST" and isinstance(data, dict) and hdrs.get("Content-Type", "").startswith("application/x-www-form-urlencoded"):
            body = urllib.parse.urlencode(data).encode("utf-8")
        else:
            body = json.dumps(data, ensure_ascii=False).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            status = resp.status
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        status = exc.code
    if status >= 400:
        raise ApiError(method, url, status, raw)
    return json.loads(raw) if raw else {}


def unwrap(payload):
    """管理面 ResponseModel 统一包一层 data。"""
    return payload.get("data") if isinstance(payload, dict) and "data" in payload else payload


def collect_pages(url, headers, page_size=100):
    items = []
    page = 1
    while True:
        data = unwrap(request(f"{url}{'&' if '?' in url else '?'}page={page}&page_size={page_size}", headers=headers))
        rows = (data or {}).get("items") or []
        items.extend(rows)
        total = (data or {}).get("total", len(items))
        if len(rows) < page_size or len(items) >= total:
            break
        page += 1
    return items


def find_or_create_instance(base, headers, ns):
    """连接已有服务：按 namespace / cluster_name 复用实例，不存在则登记。"""
    rows = collect_pages(f"{base}/api/v1/instances/", headers)
    for row in rows:
        if row.get("namespace") == ns or row.get("cluster_name") == ns:
            print(f"[seed] 连接已有服务实例: {row.get('cluster_name')} ({row.get('cluster_id')})")
            return row
    body = {
        "cluster_name": ns,
        "namespace": ns,
        "gateway_host": f"http://jiuwenswarm-gateway.{ns}:19000",
        "runtime_host": f"http://jiuwenswarm-agent-runtime.{ns}:8091",
    }
    row = unwrap(request(f"{base}/api/v1/instances/", method="POST", data=body, headers=headers))
    print(f"[seed] 创建并连接服务实例: {row.get('cluster_name')} ({row.get('cluster_id')})")
    return row


def find_or_create_model(base, headers, args):
    """新增模型模板；明确跳过 test-connection，直接创建。"""
    rows = collect_pages(f"{base}/api/v1/model-templates", headers)
    for row in rows:
        if row.get("template_name") == args.model_name:
            print(f"[seed] 模型模板已存在，复用: {args.model_name} ({row.get('template_id')})")
            return row
    body = {
        "template_name": args.model_name,
        "model_provider": args.model_provider,
        "api_base": args.api_base,
        "api_key": args.api_key,
        "model_id": args.model_id,
        "model_type": [args.model_type],
        "verify_ssl": False,
        "enabled": True,
    }
    # 按要求不调用 /api/v1/model-templates/test-connection，直接 POST 创建
    row = unwrap(request(f"{base}/api/v1/model-templates", method="POST", data=body, headers=headers))
    print(f"[seed] 模型模板创建 OK（跳过连通性测试）: {args.model_name} ({row.get('template_id')})")
    return row


def find_or_create_agent_template(base, headers, args, model_tid):
    """Agent 模板导入当前新建的模型。"""
    rows = collect_pages(f"{base}/api/v1/agent-templates/", headers)
    for row in rows:
        ref = row.get("template_ref") or {}
        if model_tid in (ref.get("default_model") or []):
            print(f"[seed] Agent 模板已导入该模型，复用: {row.get('template_name')} ({row.get('template_id')})")
            return row
    body = {
        "template_name": args.agent_template_name,
        "template_ref": {"default_model": [model_tid]},
        "enabled": True,
    }
    row = unwrap(request(f"{base}/api/v1/agent-templates/", method="POST", data=body, headers=headers))
    print(f"[seed] Agent 模板创建并导入模型 OK: {args.agent_template_name} ({row.get('template_id')})")
    return row


def ensure_agent_resource(base, headers, jid, agent_tid, name):
    rows = collect_pages(f"{base}/api/v1/instances/{jid}/agent-resources", headers)
    for row in rows:
        if row.get("ref_template_id") == agent_tid:
            print(f"[seed] 实例已绑定 Agent 资源: {row.get('resource_name')}")
            return row
    body = {
        "resource_name": name,
        "ref_template_id": agent_tid,
        # 后端要求 match_exprs 至少 1 项；[""] 表示全匹配（全员可用），入库规范化为 []
        "match_exprs": [""],
        "enabled": True,
    }
    data = unwrap(request(f"{base}/api/v1/instances/{jid}/agent-resources", method="POST", data=body, headers=headers))
    items = (data or {}).get("items") or []
    print(f"[seed] 实例绑定 Agent 资源 OK: {name}")
    return items[0] if items else data


def find_or_create_service_resource(base, headers, jid, ns):
    """把已有运行时模板（service-config-templates）绑定到实例 service-resources。"""
    rows = collect_pages(f"{base}/api/v1/instances/{jid}/service-resources", headers)
    for row in rows:
        if row.get("enabled") is not False:
            print(f"[seed] 实例已绑定运行时模板: {row.get('resource_name')} ({row.get('ref_template_id')})")
            return row
    tpls = collect_pages(f"{base}/api/v1/service-config-templates", headers)
    usable = [t for t in tpls if t.get("enabled") is not False]
    if not usable:
        raise RuntimeError("没有可用的运行时模板(service-config-templates)，请先部署或导入运行时模板")
    same_ns = [t for t in usable if t.get("namespace") == ns]
    tpl = same_ns[0] if same_ns else usable[0]
    body = {
        "resource_name": tpl.get("template_name") or f"runtime-{ns}",
        "ref_template_id": tpl["template_id"],
        # 后端要求 match_exprs 至少 1 项；[""] 表示全匹配（全员可用）
        "match_exprs": [""],
        "priority": 0,
        "enabled": True,
    }
    data = unwrap(request(f"{base}/api/v1/instances/{jid}/service-resources", method="POST", data=body, headers=headers))
    items = (data or {}).get("items") or []
    print(f"[seed] 实例绑定运行时模板 OK: {body['resource_name']} ({tpl['template_id']})")
    return items[0] if items else data


def ensure_template_version(base, headers, kind, tid):
    """幂等发布模板版本（agent-templates / service-config-templates）。

    管理面模板版本历史与实例绑定的 ref_version pin 都依赖已发布的模板版本。
    """
    tpl_base = f"{base}/api/v1/{kind}/{tid}"
    try:
        head = unwrap(request(f"{tpl_base}/versions/head", headers=headers)) or {}
    except ApiError as exc:
        if exc.status == 404:
            print(f"[seed] [WARN] {kind} 不支持模板版本 API（404），跳过: {tid}", file=sys.stderr)
            return None
        raise
    latest = head.get("latest_version")
    if latest:
        print(f"[seed] {kind} 模板版本已存在，跳过: {tid}@{latest}")
        return latest
    # save_draft 对已有草稿会复用旧快照；重建草稿保证抓到当前 live 模板快照
    if head.get("draft"):
        request(f"{tpl_base}/draft", method="DELETE", headers=headers)
        print(f"[seed] 清理未发布的陈旧模板草稿: {kind}/{tid}")
    request(f"{tpl_base}/draft", method="PUT", data={}, headers=headers)
    created = unwrap(request(f"{tpl_base}/versions", method="POST",
                             data={"description": "seed initial config"}, headers=headers)) or {}
    version = created.get("version") or head.get("next_version") or "1.0.0"
    print(f"[seed] {kind} 模板版本发布 OK: {tid}@{version}")
    return version


def ensure_resource_pin(base, headers, jid, kind, template_id, version):
    """为已存在但 ref_version 为空的实例资源补绑模板版本（幂等）。"""
    if not version:
        return False
    rows = collect_pages(f"{base}/api/v1/instances/{jid}/{kind}", headers)
    changed = False
    for row in rows:
        if row.get("ref_template_id") != template_id or row.get("ref_version"):
            continue
        rid = row.get("resource_id")
        if not rid:
            continue
        body = {
            "match_exprs": row.get("match_expr") or [""],
            "resource_name": row.get("resource_name") or "",
            "enabled": row.get("enabled", True),
            "ref_version": version,
        }
        if kind == "service-resources":
            body["priority"] = row.get("priority") or 0
        request(f"{base}/api/v1/instances/{jid}/{kind}/{rid}",
                method="PATCH", data=body, headers=headers)
        print(f"[seed] 实例资源补绑版本 OK: {kind}/{rid} -> {version}")
        changed = True
    return changed


def bind_all_users_and_orgs(idp, base, headers, jid):
    """用户和组织填「所有」：绑定 identity 中全部 active 用户/组织。"""
    users = [u["user_id"] for u in collect_pages(f"{idp}/v1/users", headers) if u.get("status") == "active"]
    orgs = [o["group_id"] for o in collect_pages(f"{idp}/v1/orgs", headers) if o.get("status") == "active"]
    for kind, path, ids in (("用户", "users", users), ("组织", "orgs", orgs)):
        if not ids:
            print(f"[seed] 无 active {kind}，跳过")
            continue
        existing = unwrap(request(f"{base}/api/v1/instances/{jid}/{path}", headers=headers)) or {}
        already = set(existing.get("user_ids") or existing.get("group_ids") or [])
        todo = [x for x in ids if x not in already]
        if not todo:
            print(f"[seed] 全部 {kind} 已绑定（{len(ids)} 项）")
            continue
        try:
            request(f"{base}/api/v1/instances/{jid}/{path}", method="POST",
                    data={"ids": todo, "login_policy": "allow", "enabled": True}, headers=headers)
            print(f"[seed] 已绑定全部 {kind}（新增 {len(todo)}/{len(ids)}）: {', '.join(todo)}")
        except ApiError as exc:
            # __none__（无组织）等系统保留组可能不允许绑定，逐个重试并告警
            print(f"[seed] 批量绑定 {kind} 失败，改为逐个重试: {exc}")
            for item in todo:
                try:
                    request(f"{base}/api/v1/instances/{jid}/{path}", method="POST",
                            data={"ids": [item], "login_policy": "allow", "enabled": True}, headers=headers)
                    print(f"[seed]   绑定 {kind} OK: {item}")
                except ApiError as one:
                    print(f"[seed]   [WARN] 绑定 {kind} 跳过 {item}: {one}", file=sys.stderr)


def ensure_cluster_config_deployed(base, headers, jid):
    """发布并下发集群配置版本，确保管理面配置同步到网关库（幂等）。

    播种只写管理面 live 表；用户面 models.list 按 bot_id 读网关库，
    只有 deploy 版本才会触发 sync_data_to_gateway。已有生效版本时跳过，
    避免重复建版本或覆盖用户后续在管理面页面上的配置变更。
    """
    cfg = f"{base}/api/v1/instances/{jid}/config"
    try:
        head = unwrap(request(f"{cfg}/versions/head", headers=headers)) or {}
    except ApiError as exc:
        if exc.status == 404:
            # 老版本 manager-server 无集群配置版本接口，不阻塞播种
            print("[seed] [WARN] 管理面不支持集群配置版本 API（404），跳过下发；"
                  "请升级 manager-server 或在页面手工执行配置下发", file=sys.stderr)
            return
        raise
    effective = head.get("effective_version")
    if effective:
        print(f"[seed] 集群配置版本已生效，跳过下发: {effective}")
        return

    latest = head.get("latest_version")
    if latest:
        version = latest
        print(f"[seed] 发现未下发的集群配置版本 {version}，直接 deploy")
    else:
        # save_draft 对已有草稿会复用旧快照；重建草稿保证抓到本次播种后的 live 快照
        if head.get("draft"):
            request(f"{cfg}/draft", method="DELETE", headers=headers)
            print("[seed] 清理未发布的陈旧集群草稿，按当前 live 配置重建")
        request(f"{cfg}/draft", method="PUT", data={}, headers=headers)
        created = unwrap(request(f"{cfg}/versions", method="POST",
                                 data={"description": "seed initial config"},
                                 headers=headers)) or {}
        version = created.get("version") or head.get("next_version") or "1.0.0"
        print(f"[seed] 集群配置草稿发布 OK: {version}")

    request(f"{cfg}/versions/{version}/deploy", method="POST", headers=headers)
    print(f"[seed] 集群配置下发网关 OK: {version}")


def main():
    ap = argparse.ArgumentParser(description="K8s 模式管理面播种（幂等）")
    ap.add_argument("--identity", required=True, help="identity 基地址，如 http://10.x.x.x:8770")
    ap.add_argument("--manager", required=True, help="manager-server 基地址，如 http://10.x.x.x:8765")
    ap.add_argument("--ns", required=True, help="namespace / 实例名，如 dev-b")
    ap.add_argument("--admin-user", default="admin")
    ap.add_argument("--admin-password", default="admin")
    ap.add_argument("--model-name", default="GLM-5.4")
    ap.add_argument("--model-provider", default="OpenAI")
    ap.add_argument("--api-base", default=os.environ.get("SEED_API_BASE"), help="模型服务地址，例如 https://host/v1")
    ap.add_argument("--api-key", default=os.environ.get("SEED_API_KEY"), help="真实模型 API Key（也可用 SEED_API_KEY 环境变量）")
    ap.add_argument("--model-id", default="GLM-5.4")
    ap.add_argument("--model-type", default="default")
    ap.add_argument("--agent-template-name", default="agent-001")
    args = ap.parse_args()
    if not args.api_base or not args.api_key:
        ap.error("必须通过参数或 SEED_API_BASE / SEED_API_KEY 提供真实模型配置")

    idp = args.identity.rstrip("/")
    base = args.manager.rstrip("/")

    # 1) admin 登录
    tok = unwrap(request(f"{idp}/v1/auth/token", method="POST",
                         data={"username": args.admin_user, "password": args.admin_password},
                         headers={"Content-Type": "application/x-www-form-urlencoded"}))["access_token"]
    headers = {"Authorization": f"Bearer {tok}"}
    print("[seed] 1) admin 登录 OK")

    # 2) 连接已有服务
    inst = find_or_create_instance(base, headers, args.ns)
    jid = inst["cluster_id"]

    # 3) 新增模型（忽视测试，直接创建）
    model = find_or_create_model(base, headers, args)

    # 4) Agent 模板导入当前新建的模型，并发布模板版本（绑定前发布，便于自动 pin）
    agent_tpl = find_or_create_agent_template(base, headers, args, model["template_id"])
    agent_ver = ensure_template_version(base, headers, "agent-templates", agent_tpl["template_id"])
    ensure_agent_resource(base, headers, jid, agent_tpl["template_id"], args.agent_template_name)

    # 5) 绑定运行时模板（service-config-templates → service-resources）并发布模板版本
    svc_res = find_or_create_service_resource(base, headers, jid, args.ns)
    svc_tid = svc_res.get("ref_template_id")
    svc_ver = ensure_template_version(base, headers, "service-config-templates", svc_tid) if svc_tid else None

    # 6) 用户和组织填所有
    bind_all_users_and_orgs(idp, base, headers, jid)

    # 7) 发布并下发集群配置版本到网关（否则页面模型列表为空）
    ensure_cluster_config_deployed(base, headers, jid)

    # 8) 补绑实例资源的 ref_version：必须放在集群版本 deploy 之后，
    #    否则 deploy 会用版本快照覆盖 live 资源表，把刚补上的 pin 清掉
    ensure_resource_pin(base, headers, jid, "agent-resources", agent_tpl["template_id"], agent_ver)
    if svc_tid:
        ensure_resource_pin(base, headers, jid, "service-resources", svc_tid, svc_ver)

    print(f"[seed] 完成: ns={args.ns} instance={jid} model={model['template_id']} agent_template={agent_tpl['template_id']}")


if __name__ == "__main__":
    main()
