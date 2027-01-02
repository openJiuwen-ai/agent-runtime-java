# coding: utf-8
"""Provision management-plane identities used by the memory isolation E2E.

This intentionally uses only public Identity and Manager HTTP APIs.  It does
not edit either SQLite database directly.
"""

from __future__ import annotations

import argparse
from pathlib import Path

import httpx


def _load_env(path: Path) -> dict[str, str]:
    return {
        key: value
        for line in path.read_text(encoding="utf-8").splitlines()
        if "=" in line
        for key, value in [line.split("=", 1)]
    }


def _user_id(client: httpx.Client, identity: str, headers: dict,
             username: str, password: str) -> str:
    lookup = client.get(
        f"{identity}/v1/users/by-username/{username}", headers=headers)
    if lookup.status_code == 200:
        return str(lookup.json()["user_id"])

    response = client.post(
        f"{identity}/v1/users/",
        headers=headers,
        json={
            "username": username,
            "password": password,
            "display_name": username,
        },
    )
    if response.status_code == 400 and "already exists" in response.text:
        pass
    elif response.status_code not in (200, 409):
        response.raise_for_status()
    lookup = client.get(
        f"{identity}/v1/users/by-username/{username}", headers=headers)
    lookup.raise_for_status()
    return str(lookup.json()["user_id"])


def _org_id(client: httpx.Client, identity: str, headers: dict,
            display_name: str) -> str:
    rows = client.get(
        f"{identity}/v1/orgs/",
        headers=headers,
        params={"page": 1, "page_size": 200},
    ).json()["items"]
    matches = [row for row in rows if row.get("display_name") == display_name]
    if matches:
        return str(matches[0]["group_id"])

    response = client.post(
        f"{identity}/v1/orgs/",
        headers=headers,
        json={"display_name": display_name},
    )
    if response.status_code == 400 and "already exists" in response.text:
        pass
    elif response.status_code not in (200, 409):
        response.raise_for_status()
    rows = client.get(
        f"{identity}/v1/orgs/",
        headers=headers,
        params={"page": 1, "page_size": 200},
    ).json()["items"]
    matches = [row for row in rows if row.get("display_name") == display_name]
    if not matches:
        raise RuntimeError(f"org not found after create: {display_name}")
    return str(matches[0]["group_id"])


def _post(client: httpx.Client, url: str, headers: dict, body: dict) -> None:
    response = client.post(url, headers=headers, json=body)
    response.raise_for_status()


def provision(args: argparse.Namespace) -> dict[str, str]:
    identity = args.identity.rstrip("/")
    manager = args.manager.rstrip("/")
    seed = _load_env(Path(args.seed_env))
    jid, org1, bot = seed["SEED_JID"], seed["SEED_ORG"], seed["SEED_BOT"]

    with httpx.Client(timeout=30) as client:
        admin_response = client.post(
            f"{identity}/v1/auth/token",
            data={"username": "admin", "password": args.admin_password},
        )
        admin_response.raise_for_status()
        headers = {
            "Authorization": f"Bearer {admin_response.json()['access_token']}"
        }

        user2 = _user_id(client, identity, headers, "user2", "user2")
        user3 = _user_id(client, identity, headers, "user3", "user3")
        org2 = _org_id(client, identity, headers, "org-memory-2")

        # user2 is in both organizations: the same-tenant pair is user1/user2,
        # while the cross-tenant pair is org1/user2 versus org2/user2.
        _post(
            client,
            f"{identity}/v1/orgs/{org1}/members",
            headers,
            {"user_ids": ["user2"]},
        )
        _post(
            client,
            f"{identity}/v1/orgs/{org2}/members",
            headers,
            {"user_ids": ["user2", "user3"]},
        )
        _post(
            client,
            f"{manager}/api/v1/instances/{jid}/users",
            headers,
            {"ids": ["user2", "user3"]},
        )
        _post(
            client,
            f"{manager}/api/v1/instances/{jid}/orgs",
            headers,
            {"ids": [org2]},
        )

        agent_resources = client.get(
            f"{manager}/api/v1/instances/{jid}/agent-resources",
            headers=headers,
        ).json()["data"]["items"]
        service_resources = client.get(
            f"{manager}/api/v1/instances/{jid}/service-resources",
            headers=headers,
        ).json()["data"]["items"]
        if not agent_resources or not service_resources:
            raise RuntimeError("instance resources are not provisioned")

        agent = agent_resources[0]
        service = service_resources[0]
        users_expr = "user_id in ('user1', 'user2', 'user3')"
        orgs_expr = f"group_id in ('{org1}', '{org2}')"
        agent_patch = {
            "ref_template_id": agent["ref_template_id"],
            "match_exprs": [users_expr, orgs_expr],
            "resource_name": agent["resource_name"],
            "enabled": True,
        }
        service_patch = {
            "ref_template_id": service["ref_template_id"],
            "match_exprs": [users_expr, orgs_expr],
            "resource_name": service["resource_name"],
            "priority": service.get("priority", 0),
            "enabled": True,
        }
        agent_response = client.patch(
            f"{manager}/api/v1/instances/{jid}/agent-resources/"
            f"{agent['resource_id']}",
            headers=headers,
            json=agent_patch,
        )
        agent_response.raise_for_status()
        service_response = client.patch(
            f"{manager}/api/v1/instances/{jid}/service-resources/"
            f"{service['resource_id']}",
            headers=headers,
            json=service_patch,
        )
        service_response.raise_for_status()

    result = {
        "SEED_USER2": user2,
        "SEED_USER3": user3,
        "SEED_ORG2": org2,
        "SEED_AGENT_RESOURCE": str(agent["resource_id"]),
        "SEED_SERVICE_RESOURCE": str(service["resource_id"]),
        "SEED_BOT": bot,
    }
    if args.out_env:
        Path(args.out_env).write_text(
            "".join(f"{key}={value}\n" for key, value in result.items()),
            encoding="utf-8",
        )
    return result


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--identity", required=True)
    parser.add_argument("--manager", required=True)
    parser.add_argument("--seed-env", required=True)
    parser.add_argument("--admin-password", required=True)
    parser.add_argument("--out-env", default="")
    args = parser.parse_args()
    result = provision(args)
    print(
        "[memory-isolation] provisioned "
        f"user2={result['SEED_USER2']} user3={result['SEED_USER3']} "
        f"org2={result['SEED_ORG2']}"
    )


if __name__ == "__main__":
    main()
