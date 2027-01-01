# coding: utf-8
"""创建可聊天的实例链:实例+容器模板+服务模板+服务资源+模型模板+Agent模板+Agent资源。

等价 jiuwenswarm-ee-lite 仓 e2e 的 chat_setup 夹具,用 argparse 便于 shell 调用。
用法:
  python seed_instance.py --manager http://127.0.0.1:8765 --identity http://127.0.0.1:8770 \
      --admin-password admin --user user1 --user-password user1 \
      --pod-compat E:/.../pod_shim --gateway http://127.0.0.1:19000 \
      --user-backend http://127.0.0.1:19013
"""

import argparse
import uuid
from pathlib import Path

import httpx


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manager", required=True)
    ap.add_argument("--identity", required=True)
    ap.add_argument("--gateway", required=True)
    ap.add_argument("--runtime", required=True)
    ap.add_argument("--user-web", required=True)
    ap.add_argument("--user-backend", required=True)
    ap.add_argument("--admin-password", required=True)
    ap.add_argument("--user", default="user1")
    ap.add_argument("--user-password", required=True)
    ap.add_argument("--pod-compat", required=True, help="pod 兼容垫片目录(正斜杠)")
    ap.add_argument("--gateway-db", required=True, help="gateway.db 路径(写 cluster_identity)")
    ap.add_argument("--out-env", required=True, help="导出变量文件路径")
    ap.add_argument("--agent-implementation", choices=("python", "java"), default="python")
    ap.add_argument("--agent-host", default="127.0.0.1")
    ap.add_argument(
        "--skip-memory-isolation",
        action="store_true",
        help="跳过多用户/多租户记忆隔离 E2E 的管理面播种",
    )
    args = ap.parse_args()

    base = args.manager.rstrip("/")
    POD_CONCURRENCY, SCOPE_CONCURRENCY = 20, 400
    idp = args.identity.rstrip("/")
    c = httpx.Client(timeout=30)

    # 1) admin 登录
    r = c.post(f"{idp}/v1/auth/token", data={
        "username": "admin", "password": args.admin_password})
    r.raise_for_status()
    admin = r.json()["access_token"]
    h = {"Authorization": f"Bearer {admin}"}
    print("[seed] admin 登录 OK")

    # 1.5) 清场上次残留的 shell-/cluster- 实例(manager 对 gateway_host 做唯一性校验且
    #     127.0.0.1/localhost 等价归一——旧实例不删,换拼写也建不了。对齐
    #     ee-lite e2e conftest._purge_stale_test_instances 的做法)
    try:
        r = c.get(f"{base}/api/v1/instances/", params={"page": 1, "page_size": 200},
                  headers=h)
        r.raise_for_status()
        data = r.json().get("data")
        rows = data.get("items") if isinstance(data, dict) else (data or [])
        for row in rows or []:
            name = str((row or {}).get("cluster_name") or (row or {}).get("jiuwenclaw_name") or "")
            jid_old = str((row or {}).get("cluster_id") or (row or {}).get("jiuwenclaw_id") or "")
            if jid_old and (name.startswith("shell-") or name.startswith("cluster-")):
                c.delete(f"{base}/api/v1/instances/{jid_old}", headers=h)
                print(f"[seed] 清理残留实例: {name} ({jid_old})")
    except Exception as exc:  # noqa: BLE001 - 清场失败不挡播种
        print(f"[seed] 残留实例清理跳过: {exc}")

    # 2) Sign in as the workspace user.
    r = c.post(f"{idp}/v1/auth/token", data={
        "username": args.user, "password": args.user_password})
    r.raise_for_status()
    user1 = r.json()["access_token"]

    # 3) 建实例(用户面 HTTP 上游登记到用户面后端)
    name = f"cluster-{uuid.uuid4().hex[:8]}"
    # gateway_host 等字段被 manager 唯一性校验:若已有实例占用某拼写,自动换另一种
    # (127.0.0.1 与 localhost 等价,仅登记字符串不同)。
    def _alt(url: str) -> str:
        return url.replace("127.0.0.1", "localhost")
    body = {
        "cluster_name": name,
        "gateway_host": _alt(args.gateway),
        "runtime_host": _alt(args.runtime),
        "user_web_host": _alt(args.user_web),
        "gateway_web_http_host": args.user_backend,
    }
    r = c.post(f"{base}/api/v1/instances/", headers=h, json=body)
    if r.status_code == 400 and "already in use" in r.text:
        # 换另一种拼写重试
        for key in ("gateway_host", "runtime_host", "user_web_host"):
            body[key] = body[key].replace("localhost", "127.0.0.1")
        r = c.post(f"{base}/api/v1/instances/", headers=h, json=body)
    assert r.status_code == 200, r.text
    jid = r.json()["data"].get("cluster_id") or r.json()["data"]["jiuwenclaw_id"]   # 真实 id(cluster 重命名后取 cluster_id)
    print(f"[seed] 实例 {name} → jid={jid} 创建 OK")

    # 3.5) identity 建组织 + 拉用户入组(企业准入要求聊天 group_id ∈ 用户
    #     组织——enterprise_backend resolve 的 group 校验查 identity orgs;
    #     用户面 WS 的 group_id 用本组织 id)
    r = c.post(f"{idp}/v1/orgs/", headers=h, json={
        "display_name": f"org-{jid[:8]}"})
    assert r.status_code == 200, r.text
    org_id = r.json()["group_id"]   # identity IAM 返回扁平对象(无 data 包装)
    r = c.post(f"{idp}/v1/orgs/{org_id}/members", headers=h, json={
        "user_ids": [args.user]})
    assert r.status_code == 200, r.text
    print(f"[seed] 组织 {org_id} 已建,{args.user} 已入组")

    # 4) 模型模板(mock LLM 不在此脚本内,由环境变量 MODEL_API_BASE 指定;可留空走占位)
    suffix = uuid.uuid4().hex[:8]
    import os
    model_api_base = os.environ.get("SEED_MODEL_API_BASE", "http://127.0.0.1:65501/v1")
    r = c.post(f"{base}/api/v1/model-templates", headers=h, json={
        "template_name": f"model-{suffix}",
        "model_type": ["default"],
        "api_base": model_api_base,
        "api_key": os.environ.get("SEED_MODEL_API_KEY", "sk-shell"),
        "model_id": os.environ.get("SEED_MODEL_NAME", "mock-model"),
        "model_provider": "OpenAI",
        "enable_streaming": True,
    })
    assert r.status_code == 200, r.text
    model_tid = r.json()["data"]["template_id"]
    print(f"[seed] 模型模板 {model_tid} OK")

    # 5) Agent 模板(default_model 槽位引用模型模板)
    r = c.post(f"{base}/api/v1/agent-templates/", headers=h, json={
        "template_name": f"agent-template-{suffix}",
        "template_ref": {"default_model": [model_tid]},
        "enabled": True,
    })
    assert r.status_code == 200, r.text
    agent_tid = r.json()["data"]["template_id"]

    # 6) Agent 资源(实例绑定;user1 可用)
    r = c.post(f"{base}/api/v1/instances/{jid}/agent-resources", headers=h, json={
        "resource_name": f"agent-{suffix}",
        "ref_template_id": agent_tid,
        "match_exprs": [f"user_id == '{args.user}'", f"group_id == '{org_id}'"],
    })
    assert r.status_code == 200, r.text
    bot_id = r.json()["data"]["items"][0]["resource_id"]

    # 7) 容器模板(env:模型凭证改走模型模板,这里仅保留 edition/垫片/http 门)
    if args.agent_implementation == "java":
        pod_ports = [{"name": "sse", "containerPort": 8766}]
        pod_env = [
            {"name": "JIUWENSWARM_EDITION", "value": "enterprise"},
            {"name": "GATEWAY_SQLITE_PATH", "value": "${GATEWAY_SQLITE_PATH}"},
            {"name": "GATEWAY_DB_TYPE", "value": "sqlite"},
            {"name": "JAVA_LITE_ADDITIONAL_CONFIG", "value": "${JAVA_LITE_ADDITIONAL_CONFIG}"},
            {"name": "JIUWEN2_ENDPOINT", "value": "${JIUWEN2_ENDPOINT}"},
            {"name": "JIUWEN2_API_KEY", "value": "${JIUWEN2_API_KEY}"},
        ]
        if args.agent_host not in ("127.0.0.1", "localhost"):
            raise ValueError("Java Lite 当前仅支持本机 Pod 部署,agent-host 不能是远端地址")
    else:
        pod_ports = [{"name": "sse", "containerPort": 18092}]
        pod_env = [
            {"name": "JIUWENSWARM_EDITION", "value": "enterprise"},
            {"name": "JIUWENSWARM_CONFIG_SOURCE", "value": "enterprise"},
            {"name": "AGENT_HTTP_ENABLED", "value": "true"},
            {"name": "PYTHONPATH", "value": "${LITE_POD_COMPAT_PATH}"},
            {"name": "GATEWAY_SQLITE_PATH", "value": "${GATEWAY_SQLITE_PATH}"},
            {"name": "GATEWAY_DB_TYPE", "value": "sqlite"},
        ]
    r = c.post(f"{base}/api/v1/container-templates", headers=h, json={
        "template_name": f"container-{suffix}",
        "container_id": f"agent-{suffix}",
        "name": "agent",
        "image": "local/agentserver:shell",
        "ports": pod_ports,
        "env": pod_env,
    })
    assert r.status_code == 200, r.text
    container_id = r.json()["data"]["container_id"]

    # 8) 服务模板(当前 Manager 使用复数尾缀;兼容仍提供单数尾缀的版本)
    service_path = "/api/v1/service-config-templates"
    #    并发显式声明:单 pod 20、scope 200——不传则落运行时模板默认 2/3。
    #    max_pods=⌈scope/pod⌉=10,由 autoscaler 维护)
    r = c.post(f"{base}{service_path}", headers=h, json={
        "template_name": f"service-{suffix}",
        "main_container_id": container_id,
        "min_idle_pods": 1,
        "ready_timeout": 600,
        "pod_concurrency": POD_CONCURRENCY,
        "scope_concurrency": SCOPE_CONCURRENCY,
    })
    assert r.status_code == 200, r.text
    service_tid = r.json()["data"]["template_id"]
    r = c.post(f"{base}/api/v1/instances/{jid}/service-resources", headers=h, json={
        "resource_name": f"service-resource-{suffix}",
        "ref_template_id": service_tid,
        "match_exprs": [f"user_id == '{args.user}'", f"group_id == '{org_id}'"],
    })
    assert r.status_code == 200, r.text
    svc_rid = r.json()["data"]["items"][0]["resource_id"]

    # Agent 资源已直接包含模板引用;当前 Manager 不再提供 agent-definitions 写接口。

    # 9) 授权 user1 使用本实例(enterprise_backend 准入查询 user_access_instance_grant)
    r = c.post(f"{base}/api/v1/instances/{jid}/users", headers=h, json={
        "ids": [args.user],
    })
    assert r.status_code == 200, r.text
    print(f"[seed] 已授权 {args.user} 使用实例")

    # 9.5) cluster_identity(用户面准入的实例身份):gateway tip 的
    #     user_plane_auth 需要 gateway 库 cluster_identity 唯一行才知道自己
    #     属于哪个实例,而 manager 的推送尚未实现该类型(agent-runtime 全仓
    #     无引用)——seed 直接写行,上游补齐推送后本段可删。
    import sqlite3
    from datetime import datetime, timezone
    now = datetime.now(timezone.utc).isoformat(timespec="seconds")
    gconn = sqlite3.connect(args.gateway_db)
    # 上游契约:cluster_identity 全表恰好一行(repo.get() 见多行即
    # MultipleResultsFound)——先清历史行(历次 bind 的 INSERT OR REPLACE
    # 因自增 id 会堆积)再写唯一行。
    gconn.execute("DELETE FROM cluster_identity")
    gconn.execute(
        "INSERT INTO cluster_identity "
        "(cluster_id, cluster_name, namespace, revision, data, created_at, updated_at) "
        "VALUES (?, ?, 'default', 1, NULL, ?, ?)",
        (jid, name, now, now),
    )
    # 9.6) preferred_language 默认中文:上游解析链 用户行 → __default__ 行 →
    #     yaml → "en"——首登无任何行时前端会被切英文。只写 __default__ 兜底行
    #     (覆盖所有用户);用户自己的行由登录/偏好保存流程自动创建。
    gconn.execute("DELETE FROM user_preference WHERE user_id = '__default__'")
    gconn.execute(
        "INSERT INTO user_preference (user_id, preferred_language, revision, "
        "created_at, updated_at) VALUES ('__default__', 'zh', 1, ?, ?)",
        (now, now),
    )
    gconn.commit()
    gconn.close()
    print("[seed] preferred_language=zh 已写入 gateway 库(__default__)")

    # 供 61-chat.sh source 使用
    env_file = args.out_env
    with open(env_file, "w", encoding="utf-8") as f:
        f.write(f"SEED_JID={jid}\n")
        f.write(f"SEED_POD_CONCURRENCY={POD_CONCURRENCY}\n")
        f.write(f"SEED_SCOPE_CONCURRENCY={SCOPE_CONCURRENCY}\n")
        f.write(f"SEED_ORG={org_id}\n")
        f.write(f"SEED_BOT={bot_id}\n")
        f.write(f"SEED_TOKEN={user1}\n")
    print(f"[seed] 实例链就绪(jid={jid} bot={bot_id} org={org_id}),环境已写入 {env_file}")

    # Java 本地调试默认启用 agent-memory 隔离 E2E 所需的管理面身份。
    # 这一步只调用公开的 Identity/Manager API，并写成 memory_isolation.env；
    # 重复执行 seed_instance.py 时会复用已有用户、组织和实例资源。
    if args.agent_implementation == "java" and not args.skip_memory_isolation:
        from memory_isolation_setup import provision  # local tools module

        isolation_env = Path(env_file).with_name("memory_isolation.env")
        isolation = provision(argparse.Namespace(
            identity=args.identity,
            manager=args.manager,
            seed_env=env_file,
            admin_password=args.admin_password,
            out_env=str(isolation_env),
        ))
        print(
            "[seed] 记忆隔离身份就绪: "
            f"user2={isolation['SEED_USER2']} "
            f"user3={isolation['SEED_USER3']} "
            f"org2={isolation['SEED_ORG2']} "
            f"env={isolation_env}"
        )


if __name__ == "__main__":
    main()
