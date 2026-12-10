#!/usr/bin/env python3
"""Align the active TradeAgent payment mock rules with TradeAgent's gateway contract.

TradeAgent parses mock responses as a flat JSON object (it never unwraps a
``{code,message,data}`` envelope). The four rules updated here are the live
``/pay``, ``/refund``, ``/query`` and ``/close`` rules used by
``MockChannelGateway``.

Only ``responseBody`` is changed. Every other rule property (name, method,
path, matcher, delay, priority, enabled state, environment and expiry/permanent
state) is sent back unchanged, so running this script never enables/disables a
rule or moves it to another environment. Rules 72-75 are not touched.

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


def request_payload(rule: dict, response_body: str) -> dict:
    """Build a full update request while preserving expiry/permanent state.

    Omitting ``permanent``/``expiresAt`` makes the update endpoint keep the
    rule's current expiry, which is what we want for permanent rules.
    """
    return {
        "name": rule["name"],
        "path": rule["path"],
        "method": rule["method"],
        "matchHeaders": rule.get("matchHeaders") or {},
        "matchQuery": rule.get("matchQuery") or {},
        "bodyMatchType": rule.get("bodyMatchType"),
        "bodyMatchValue": rule.get("bodyMatchValue"),
        "statusCode": rule.get("statusCode"),
        "contentType": rule.get("contentType"),
        "responseBody": response_body,
        "responseHeaders": rule.get("responseHeaders") or {},
        "delayMs": rule.get("delayMs"),
        "priority": rule.get("priority"),
        "enabled": rule.get("enabled"),
        "environmentId": rule.get("environmentId"),
        "sourceIps": rule.get("sourceIps"),
        "targetHost": rule.get("targetHost"),
    }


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
        ]
        if len(matches) != 1:
            raise ApiError(
                f"expected exactly one {method} {path} rule in environment "
                f"{environment['code']}, found {len(matches)}"
            )
        rule = matches[0]
        new_body = target["responseBody"]
        try:
            same = json.loads(rule.get("responseBody") or "null") == json.loads(new_body)
        except json.JSONDecodeError:
            same = rule.get("responseBody") == new_body
        if same:
            print(f"  [ok]    {method} {path} id={rule['id']} already aligned")
            unchanged += 1
            continue
        print(f"  [plan]  {method} {path} id={rule['id']} name={rule.get('name')}")
        print(f"          before: {rule.get('responseBody')}")
        print(f"          after : {new_body}")
        if not args.apply:
            updated += 1
            continue
        payload = request_payload(rule, new_body)
        status, saved = client.request(
            "PUT", f"/api/http-rules/{rule['id']}", payload
        )
        if status != 200:
            raise ApiError(f"update {rule['id']} returned HTTP {status}")
        if saved.get("responseBody") != new_body:
            raise ApiError(f"update {rule['id']} did not persist the new body")
        for field in ("enabled", "environmentId", "permanent", "expiresAt"):
            if field in rule and saved.get(field) != rule.get(field):
                raise ApiError(
                    f"update {rule['id']} changed preserved field {field}: "
                    f"{rule.get(field)!r} -> {saved.get(field)!r}"
                )
        print(f"          wrote id={rule['id']} enabled={saved.get('enabled')} "
              f"environmentId={saved.get('environmentId')}")
        updated += 1

    print(f"== Done: changed={updated} unchanged={unchanged} mode="
          f"{'apply' if args.apply else 'dry-run'}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except ApiError as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1)
