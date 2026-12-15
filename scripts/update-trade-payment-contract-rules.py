#!/usr/bin/env python3
"""Align the active TradeAgent payment mock rules with TradeAgent's gateway contract.

TradeAgent parses mock responses as a flat JSON object (it never unwraps a
``{code,message,data}`` envelope). Rules are matched by method + path in the
``dev`` environment.

For each rule in the spec:
  * ``responseBody`` is applied;
  * ``bodyMatchType`` / ``bodyMatchValue`` are applied when present in the spec;
  * a missing rule (for example ``/refund-query``) is created enabled and
    permanent in the target environment.

Everything else already on an existing rule (name, delay, priority, enabled
state, environment, expiry/permanent state) is preserved. Conditional scenario
rules on ``/pay`` (for example the ``X-Mock-Scenario`` rules) are matched separately
and managed by ``seed-trade-payment-exception-rules.sh``.

Usage:
    python3 scripts/update-trade-payment-contract-rules.py --dry-run
    python3 scripts/update-trade-payment-contract-rules.py --apply

Authenticated instances: set MOCK_ADMIN_USER / MOCK_ADMIN_PASSWORD
(defaults admin/admin123). Local single-user mode needs no login.
"""
from __future__ import annotations

import argparse
import http.cookiejar
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SPEC = ROOT / "scripts" / "seeds" / "trade-payment-contract-rules.json"
DEFAULT_BASE = os.environ.get("BASE_URL", "http://127.0.0.1:8081")


class ApiError(RuntimeError):
    pass


class Client:
    def __init__(self, base: str) -> None:
        self.base = base.rstrip("/")
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.jar)
        )

    def request(self, method: str, path: str, payload: dict | None = None):
        data = None
        headers = {"Accept": "application/json"}
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(
            self.base + path, data=data, headers=headers, method=method
        )
        try:
            with self.opener.open(req, timeout=15) as resp:
                body = resp.read().decode("utf-8")
                return resp.status, json.loads(body) if body else None
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", "replace")
            raise ApiError(f"{method} {path} -> HTTP {exc.code}: {body}") from exc

    def login(self) -> None:
        _, me = self.request("GET", "/api/auth/me")
        if (me or {}).get("mode") == "local":
            print("   local single-user mode")
            return
        username = os.environ.get("MOCK_ADMIN_USER", "admin")
        password = os.environ.get("MOCK_ADMIN_PASSWORD", "admin123")
        status, _ = self.request(
            "POST",
            "/api/auth/login",
            {"username": username, "password": password},
        )
        if status != 200:
            raise ApiError(f"login failed with HTTP {status}")
        print(f"   authenticated as {username}")


def pick_by_code(items: list[dict], code: str, label: str) -> dict:
    for item in items:
        if item.get("code") == code:
            return item
    available = ", ".join(str(item.get("code")) for item in items)
    raise ApiError(f"{label} '{code}' not found; available: {available}")


def desired_match(rule: dict, target: dict) -> tuple[str, str | None]:
    body_type = target.get("bodyMatchType", rule.get("bodyMatchType") or "NONE")
    body_value = target.get("bodyMatchValue", rule.get("bodyMatchValue"))
    return (str(body_type).upper(), body_value)


def as_mapping(value) -> dict:
    if isinstance(value, dict):
        return value
    if isinstance(value, str) and value.strip():
        try:
            parsed = json.loads(value)
        except json.JSONDecodeError:
            return {}
        return parsed if isinstance(parsed, dict) else {}
    return {}


def as_list(value) -> list:
    if isinstance(value, list):
        return value
    if isinstance(value, str) and value.strip():
        try:
            parsed = json.loads(value)
        except json.JSONDecodeError:
            return []
        return parsed if isinstance(parsed, list) else []
    return []


def is_base_rule(rule: dict) -> bool:
    """True when the rule has no header/query/body condition beyond method+path+bodyMatch."""
    return (
        not as_mapping(rule.get("matchHeaders"))
        and not as_mapping(rule.get("matchQuery"))
        and not as_list(rule.get("matchBody"))
        and not as_list(rule.get("matchConditions"))
    )


def request_payload(rule: dict, target: dict) -> dict:
    """Build a full update request while preserving expiry/permanent state.

    Omitting ``permanent``/``expiresAt`` makes the update endpoint keep the
    rule's current expiry, which is what we want for permanent rules.
    """
    body_type, body_value = desired_match(rule, target)
    return {
        "name": rule["name"],
        "path": rule["path"],
        "method": rule["method"],
        "matchHeaders": as_mapping(rule.get("matchHeaders")),
        "matchQuery": as_mapping(rule.get("matchQuery")),
        "bodyMatchType": body_type,
        "bodyMatchValue": body_value,
        "statusCode": rule.get("statusCode"),
        "contentType": rule.get("contentType"),
        "responseBody": target["responseBody"],
        "responseHeaders": as_mapping(rule.get("responseHeaders")),
        "delayMs": rule.get("delayMs"),
        "priority": rule.get("priority"),
        "enabled": rule.get("enabled"),
        "environmentId": rule.get("environmentId"),
        "sourceIps": rule.get("sourceIps"),
        "targetHost": rule.get("targetHost"),
        "matchBody": as_list(rule.get("matchBody")),
        "responseSequence": rule.get("responseSequence"),
        "matchConditions": as_list(rule.get("matchConditions")),
    }


def create_payload(target: dict, environment_id: int) -> dict:
    """Create a missing rule enabled/permanent with contract defaults."""
    method = target["method"].upper()
    path = target["path"]
    return {
        "name": target.get("name") or f"{method} {path}",
        "path": path,
        "method": method,
        "matchHeaders": target.get("matchHeaders") or {},
        "matchQuery": target.get("matchQuery") or {},
        "bodyMatchType": target.get("bodyMatchType") or "NONE",
        "bodyMatchValue": target.get("bodyMatchValue"),
        "statusCode": target.get("statusCode", 200),
        "contentType": target.get("contentType", "application/json"),
        "responseBody": target["responseBody"],
        "responseHeaders": target.get("responseHeaders") or {},
        "delayMs": target.get("delayMs", 0),
        "priority": target.get("priority", 0),
        "enabled": target.get("enabled", True),
        "environmentId": environment_id,
        "permanent": target.get("permanent", True),
        "sourceIps": target.get("sourceIps"),
        "targetHost": target.get("targetHost"),
    }


def body_equal(left: str | None, right: str | None) -> bool:
    try:
        return json.loads(left or "null") == json.loads(right or "null")
    except json.JSONDecodeError:
        return left == right


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default=DEFAULT_BASE, help="mock platform base URL")
    parser.add_argument("--spec", default=str(DEFAULT_SPEC), help="contract spec JSON")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--dry-run", action="store_true", help="print changes only")
    mode.add_argument("--apply", action="store_true", help="write changes")
    args = parser.parse_args()

    spec = json.loads(Path(args.spec).read_text(encoding="utf-8"))
    client = Client(args.base)
    print(f"== TradeAgent payment contract: {args.spec}")
    print(f"   base={client.base} apply={args.apply}")
    client.login()

    _, projects = client.request("GET", "/api/projects")
    project = pick_by_code(projects or [], spec["projectCode"], "project")
    _, environments = client.request(
        "GET", f"/api/projects/{project['id']}/environments"
    )
    environment = pick_by_code(
        environments or [], spec["environmentCode"], "environment"
    )
    _, rules = client.request(
        "GET", f"/api/projects/{project['id']}/http-rules"
    )
    print(
        f"   projectId={project['id']} environmentId={environment['id']} "
        f"code={environment['code']}"
    )

    updated = 0
    created = 0
    unchanged = 0
    for target in spec["rules"]:
        method = target["method"].upper()
        path = target["path"]
        matches = [
            rule
            for rule in rules or []
            if rule.get("environmentId") == environment["id"]
            and str(rule.get("method", "")).upper() == method
            and rule.get("path") == path
            and is_base_rule(rule)
        ]
        if len(matches) > 1:
            raise ApiError(
                f"expected at most one unconditional {method} {path} rule in environment "
                f"{environment['code']}, found {len(matches)}"
            )
        if not matches:
            payload = create_payload(target, environment["id"])
            print(f"  [create] {method} {path} name={payload['name']}")
            print(f"           body: {payload['responseBody']}")
            if not args.apply:
                created += 1
                continue
            status, saved = client.request(
                "POST", f"/api/projects/{project['id']}/http-rules", payload
            )
            if status not in (200, 201):
                raise ApiError(f"create {method} {path} returned HTTP {status}")
            print(f"           wrote id={saved.get('id')} enabled={saved.get('enabled')} "
                  f"environmentId={saved.get('environmentId')}")
            created += 1
            continue

        rule = matches[0]
        new_body = target["responseBody"]
        want_type, want_value = desired_match(rule, target)
        current_type = str(rule.get("bodyMatchType") or "NONE").upper()
        same = (
            body_equal(rule.get("responseBody"), new_body)
            and current_type == want_type
            and (rule.get("bodyMatchValue") or None) == (want_value or None)
        )
        if same:
            print(f"  [ok]    {method} {path} id={rule['id']} already aligned")
            unchanged += 1
            continue
        print(f"  [plan]  {method} {path} id={rule['id']} name={rule.get('name')}")
        print(f"          before: {rule.get('responseBody')} matcher={current_type}")
        print(f"          after : {new_body} matcher={want_type} {want_value or ''}".rstrip())
        if not args.apply:
            updated += 1
            continue
        payload = request_payload(rule, target)
        status, saved = client.request(
            "PUT", f"/api/http-rules/{rule['id']}", payload
        )
        if status != 200:
            raise ApiError(f"update {rule['id']} returned HTTP {status}")
        if not body_equal(saved.get("responseBody"), new_body):
            raise ApiError(f"update {rule['id']} did not persist the new body")
        if str(saved.get("bodyMatchType") or "NONE").upper() != want_type:
            raise ApiError(f"update {rule['id']} did not persist bodyMatchType")
        for field in ("enabled", "environmentId", "permanent", "expiresAt"):
            if field in rule and saved.get(field) != rule.get(field):
                raise ApiError(
                    f"update {rule['id']} changed preserved field {field}: "
                    f"{rule.get(field)!r} -> {saved.get(field)!r}"
                )
        print(f"          wrote id={rule['id']} enabled={saved.get('enabled')} "
              f"environmentId={saved.get('environmentId')}")
        updated += 1

    print(f"== Done: changed={updated} created={created} unchanged={unchanged} mode="
          f"{'apply' if args.apply else 'dry-run'}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except ApiError as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1)
