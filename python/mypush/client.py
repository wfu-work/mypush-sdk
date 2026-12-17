"""Zero-dependency Python server SDK for MyPush Push Center."""

from __future__ import annotations

import hashlib
import hmac
import json
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Union
from urllib import error as urllib_error
from urllib import request as urllib_request


class Priority:
    NORMAL = "normal"
    HIGH = "high"
    URGENT = "urgent"


class MyPushAPIError(Exception):
    def __init__(self, status_code: int, code: str = "", message: str = "") -> None:
        self.status_code = status_code
        self.code = code
        self.api_message = message
        detail = f"{status_code} {code}".strip()
        super().__init__(f"mypush api error ({detail}): {message}")


@dataclass
class PushTarget:
    device_ids: List[str] = field(default_factory=list)
    aliases: List[str] = field(default_factory=list)
    tags: List[str] = field(default_factory=list)
    broadcast: bool = False

    def to_dict(self) -> Dict[str, Any]:
        out: Dict[str, Any] = {}
        if self.device_ids:
            out["device_ids"] = self.device_ids
        if self.aliases:
            out["aliases"] = self.aliases
        if self.tags:
            out["tags"] = self.tags
        if self.broadcast:
            out["broadcast"] = True
        return out


@dataclass
class PushRequest:
    title: str = ""
    body: str = ""
    priority: str = Priority.HIGH
    event_id: str = ""
    event_type: str = ""
    template_code: str = ""
    vars: Dict[str, str] = field(default_factory=dict)
    deep_link: str = ""
    ttl_sec: int = 0
    data: Dict[str, str] = field(default_factory=dict)
    target: PushTarget = field(default_factory=lambda: PushTarget(broadcast=True))

    def to_dict(self) -> Dict[str, Any]:
        out: Dict[str, Any] = {"target": self.target.to_dict()}
        if self.title:
            out["title"] = self.title
        if self.body:
            out["body"] = self.body
        if self.priority:
            out["priority"] = self.priority
        if self.event_id:
            out["event_id"] = self.event_id
        if self.event_type:
            out["event_type"] = self.event_type
        if self.template_code:
            out["template_code"] = self.template_code
        if self.vars:
            out["vars"] = self.vars
        if self.deep_link:
            out["deep_link"] = self.deep_link
        if self.ttl_sec > 0:
            out["ttl_sec"] = self.ttl_sec
        if self.data:
            out["data"] = self.data
        return out


@dataclass
class PushResponse:
    msg_id: str
    event_id: str
    deduped: bool = False
    matched_count: int = 0
    online_sent: int = 0
    queued_count: int = 0
    webhook_count: int = 0
    deliveries: List[Dict[str, Any]] = field(default_factory=list)

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "PushResponse":
        return cls(
            msg_id=str(data.get("msg_id", "")),
            event_id=str(data.get("event_id", "")),
            deduped=bool(data.get("deduped", False)),
            matched_count=int(data.get("matched_count", 0)),
            online_sent=int(data.get("online_sent", 0)),
            queued_count=int(data.get("queued_count", 0)),
            webhook_count=int(data.get("webhook_count", 0)),
            deliveries=list(data.get("deliveries") or []),
        )


@dataclass
class HealthResponse:
    ok: bool
    version: str
    online_sessions: int
    uptime_sec: int


class MyPushClient:
    """Zero-dependency HTTP client for sending pushes via MyPush Push Center."""

    def __init__(self, server_url: str, app_id: str, app_secret: str, timeout: float = 10.0) -> None:
        if not server_url or not app_id or not app_secret:
            raise ValueError("server_url, app_id, and app_secret are required")
        self.server_url = server_url.strip().rstrip("/")
        self.app_id = app_id.strip()
        self.app_secret = app_secret.strip()
        self.timeout = timeout

    def _request(self, method: str, path: str, payload: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        headers: Dict[str, str] = {}
        body: Optional[bytes] = None
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
            headers["X-App-Id"] = self.app_id
            headers["Authorization"] = f"Bearer {self.app_secret}"

        req = urllib_request.Request(f"{self.server_url}{path}", data=body, headers=headers, method=method)
        try:
            with urllib_request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                return json.loads(raw) if raw else {}
        except urllib_error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            code, msg = "", raw.strip()
            try:
                parsed = json.loads(raw)
                code = str(parsed.get("code", ""))
                msg = str(parsed.get("message", msg))
            except Exception:
                pass
            raise MyPushAPIError(exc.code, code, msg) from exc

    def push(self, req: Union[PushRequest, Dict[str, Any]]) -> PushResponse:
        payload = req.to_dict() if isinstance(req, PushRequest) else req
        data = self._request("POST", "/api/v1/push", payload)
        return PushResponse.from_dict(data)

    def push_to_alias(
        self,
        alias: str,
        title: str,
        body: str,
        priority: str = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
    ) -> PushResponse:
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                target=PushTarget(aliases=[alias]),
            )
        )

    def push_to_device(
        self,
        device_id: str,
        title: str,
        body: str,
        priority: str = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
    ) -> PushResponse:
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                target=PushTarget(device_ids=[device_id]),
            )
        )

    def push_template(
        self,
        template_code: str,
        vars: Optional[Dict[str, str]] = None,
        target: Optional[PushTarget] = None,
    ) -> PushResponse:
        return self.push(
            PushRequest(
                template_code=template_code,
                vars=vars or {},
                target=target or PushTarget(broadcast=True),
            )
        )

    def health(self) -> HealthResponse:
        data = self._request("GET", "/healthz")
        return HealthResponse(
            ok=bool(data.get("ok", False)),
            version=str(data.get("version", "")),
            online_sessions=int(data.get("online_sessions", 0)),
            uptime_sec=int(data.get("uptime_sec", 0)),
        )


def verify_webhook_signature(
    secret: str,
    timestamp: Union[str, int],
    raw_body: Union[bytes, str],
    signature_header: str,
) -> bool:
    """Verifies X-MyPush-Signature ('sha256=<hex>') for custom MyPush Webhooks."""
    if not secret or not timestamp or not signature_header:
        return False
    got = signature_header.strip()
    if got.lower().startswith("sha256="):
        got = got[7:]
    got = got.lower()
    body_bytes = raw_body if isinstance(raw_body, bytes) else raw_body.encode("utf-8")
    mac = hmac.new(secret.encode("utf-8"), f"{timestamp}.".encode("utf-8") + body_bytes, hashlib.sha256)
    return hmac.compare_digest(got, mac.hexdigest())
