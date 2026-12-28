"""Zero-dependency Python server SDK for MyPush Push Center."""

from __future__ import annotations

import email.utils
import hashlib
import hmac
import json
import math
import time
import uuid
from dataclasses import dataclass, field
from datetime import timezone
from typing import Any, Dict, List, Optional, Sequence, Union
from urllib import error as urllib_error
from urllib import request as urllib_request
from urllib.parse import quote, urlencode


class Priority:
    NORMAL = "normal"
    HIGH = "high"
    URGENT = "urgent"


class MyPushError(Exception):
    """Base exception for MyPush SDK network, transport, and API errors."""


class MyPushAPIError(MyPushError):
    def __init__(
        self,
        status_code: int,
        code: str = "",
        message: str = "",
        retry_after: Optional[float] = None,
    ) -> None:
        self.status_code = status_code
        self.code = code
        self.api_message = message
        self.retry_after = retry_after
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
        if not isinstance(self.broadcast, bool):
            raise ValueError("broadcast must be boolean")
        if self.broadcast:
            out["broadcast"] = True
        return out


@dataclass
class PushRequest:
    title: str = ""
    body: str = ""
    priority: Optional[str] = None
    event_id: str = ""
    event_type: str = ""
    template_code: str = ""
    vars: Dict[str, str] = field(default_factory=dict)
    deep_link: str = ""
    ttl_sec: int = 0
    data: Dict[str, str] = field(default_factory=dict)
    target: PushTarget = field(default_factory=PushTarget)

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
class PushDelivery:
    id: str = ""
    msg_id: str = ""
    event_id: str = ""
    event_type: str = ""
    app_id: str = ""
    app_name: str = ""
    device_id: str = ""
    device_label: str = ""
    route_id: str = ""
    mode: str = ""
    priority: str = ""
    title: str = ""
    body: str = ""
    deep_link: str = ""
    seq: int = 0
    status: str = ""
    ack_latency_ms: int = 0
    error: str = ""
    created_at: str = ""
    updated_at: str = ""

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "PushDelivery":
        return cls(
            id=str(data.get("id", "")),
            msg_id=str(data.get("msg_id", "")),
            event_id=str(data.get("event_id", "")),
            event_type=str(data.get("event_type", "")),
            app_id=str(data.get("app_id", "")),
            app_name=str(data.get("app_name", "")),
            device_id=str(data.get("device_id", "")),
            device_label=str(data.get("device_label", "")),
            route_id=str(data.get("route_id", "")),
            mode=str(data.get("mode", "")),
            priority=str(data.get("priority", "")),
            title=str(data.get("title", "")),
            body=str(data.get("body", "")),
            deep_link=str(data.get("deep_link", "")),
            seq=int(data.get("seq") or 0),
            status=str(data.get("status", "")),
            ack_latency_ms=int(data.get("ack_latency_ms") or 0),
            error=str(data.get("error", "")),
            created_at=str(data.get("created_at", "")),
            updated_at=str(data.get("updated_at", "")),
        )


@dataclass
class PushResponse:
    msg_id: str
    event_id: str
    deduped: bool = False
    matched_count: int = 0
    online_sent: int = 0
    queued_count: int = 0
    webhook_count: int = 0
    deliveries: List[PushDelivery] = field(default_factory=list)

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "PushResponse":
        raw_deliveries = data.get("deliveries") or []
        deliveries = [
            item if isinstance(item, PushDelivery) else PushDelivery.from_dict(item)
            for item in raw_deliveries
            if isinstance(item, (PushDelivery, dict))
        ]
        return cls(
            msg_id=str(data.get("msg_id", "")),
            event_id=str(data.get("event_id", "")),
            deduped=bool(data.get("deduped", False)),
            matched_count=int(data.get("matched_count", 0)),
            online_sent=int(data.get("online_sent", 0)),
            queued_count=int(data.get("queued_count", 0)),
            webhook_count=int(data.get("webhook_count", 0)),
            deliveries=deliveries,
        )


@dataclass
class BroadcastJob:
    """Durable fan-out progress. Enqueued messages may still await device ACK."""
    msg_id: str
    event_id: str
    status: str
    matched_count: int = 0
    enqueued_count: int = 0
    skipped_count: int = 0
    webhook_count: int = 0
    failures: int = 0
    last_error: str = ""
    created_at: str = ""
    updated_at: str = ""
    expires_at: str = ""
    next_retry_at: Optional[str] = None
    deduped: bool = False

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "BroadcastJob":
        if not data.get("msg_id") or not data.get("event_id") or not data.get("status"):
            raise MyPushError("incomplete broadcast job response")
        return cls(**{key: data[key] for key in cls.__dataclass_fields__ if key in data})


@dataclass
class DeliveryPage:
    deliveries: List[PushDelivery]
    next_cursor: str = ""


@dataclass
class HealthResponse:
    ok: bool
    version: str
    online_sessions: int
    uptime_sec: int


def _parse_retry_after(value: Optional[str]) -> Optional[float]:
    """Parses RFC 9110 Retry-After header (delta-seconds or HTTP-date) into seconds."""
    if value is None:
        return None
    raw = value.strip()
    if not raw:
        return None
    try:
        sec = float(raw)
        if math.isfinite(sec):
            return max(0.0, sec)
    except ValueError:
        pass
    try:
        dt = email.utils.parsedate_to_datetime(raw)
        if dt is not None:
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            return max(0.0, dt.timestamp() - time.time())
    except (TypeError, ValueError):
        pass
    return None


def _validate_target(target: Any) -> None:
    keys = {"device_ids", "aliases", "tags"}
    if not isinstance(target, dict) or set(target) - keys - {"broadcast"}:
        raise ValueError("An explicit push target is required")
    count = 0
    for key in keys:
        values = target.get(key, [])
        if not isinstance(values, (list, tuple)) or any(not isinstance(v, str) or not v.strip() for v in values):
            raise ValueError("Target selectors must contain non-blank strings")
        count += len(values)
    broadcast = target.get("broadcast", False)
    if not isinstance(broadcast, bool) or broadcast == bool(count):
        raise ValueError("Provide a non-empty target or only broadcast=True")


class MyPushClient:
    """Zero-dependency HTTP client for sending pushes via MyPush Push Center."""

    def __init__(
        self,
        server_url: str,
        app_id: str,
        app_secret: str,
        timeout: float = 10.0,
        max_retries: int = 2,
        retry_base_delay: float = 0.3,
        inline_deliveries: bool = False,
    ) -> None:
        if not server_url or not server_url.strip() or not app_id or not app_id.strip() or not app_secret or not app_secret.strip():
            raise ValueError("server_url, app_id, and app_secret are required")
        self.server_url = server_url.strip().rstrip("/")
        self.app_id = app_id.strip()
        self.app_secret = app_secret.strip()
        self.timeout = timeout
        self.inline_deliveries = inline_deliveries
        self.max_retries = max(0, int(max_retries))
        self.retry_base_delay = max(0.0, float(retry_base_delay))

    @staticmethod
    def _should_retry_status(status_code: int) -> bool:
        return status_code == 429 or 500 <= status_code <= 599

    def _retry_delay(self, attempt: int, retry_after: Optional[float] = None) -> float:
        if retry_after is not None:
            return max(0.0, retry_after)
        return self.retry_base_delay * (2 ** attempt)

    def _request(self, method: str, path: str, payload: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        headers: Dict[str, str] = {}
        body: Optional[bytes] = None
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
            if path == "/api/v1/push":
                headers["X-MyPush-Target"] = "explicit"
            if not self.inline_deliveries:
                headers["X-MyPush-Response"] = "summary"
        if path.startswith(("/api/v1/push", "/api/v1/broadcasts")):
            headers["X-App-Id"] = self.app_id
            headers["Authorization"] = f"Bearer {self.app_secret}"

        url = f"{self.server_url}{path}"
        for attempt in range(self.max_retries + 1):
            req = urllib_request.Request(url, data=body, headers=headers, method=method)
            try:
                with urllib_request.urlopen(req, timeout=self.timeout) as resp:
                    raw = resp.read().decode("utf-8")
                    try:
                        return json.loads(raw) if raw else {}
                    except json.JSONDecodeError as exc:
                        raise MyPushError(f"invalid JSON response from {path}: {exc}") from exc
            except urllib_error.HTTPError as exc:
                raw = exc.read().decode("utf-8", errors="replace")
                retry_after = _parse_retry_after(exc.headers.get("Retry-After") if exc.headers else None)
                exc.close()
                code, msg = "", raw.strip()
                try:
                    parsed = json.loads(raw)
                    code = str(parsed.get("code", ""))
                    msg = str(parsed.get("message", msg))
                except Exception:
                    pass
                if self._should_retry_status(exc.code) and attempt < self.max_retries:
                    delay = self._retry_delay(attempt, retry_after)
                    if delay > 0:
                        time.sleep(delay)
                    continue
                raise MyPushAPIError(exc.code, code, msg, retry_after=retry_after) from exc
            except (urllib_error.URLError, TimeoutError, OSError) as exc:
                if attempt < self.max_retries:
                    delay = self._retry_delay(attempt)
                    if delay > 0:
                        time.sleep(delay)
                    continue
                raise MyPushError(f"mypush request failed: {exc}") from exc

        raise MyPushError("mypush request failed after retries")

    def push(self, req: Union[PushRequest, Dict[str, Any]]) -> PushResponse:
        payload = req.to_dict() if isinstance(req, PushRequest) else dict(req)
        _validate_target(payload.get("target"))
        payload["event_id"] = (payload.get("event_id") or "").strip() or f"evt_{uuid.uuid4().hex}"
        data = self._request("POST", "/api/v1/push", payload)
        return PushResponse.from_dict(data)

    def list_deliveries(self, msg_id: str, cursor: str = "", limit: int = 50) -> DeliveryPage:
        """Fetch one page. Continue with next_cursor until it is empty."""
        msg_id = msg_id.strip()
        if msg_id in ("", ".", "..") or type(limit) is not int or not 1 <= limit <= 200:
            raise ValueError("A message ID and a limit between 1 and 200 are required")
        query = {"limit": str(limit)}
        if cursor:
            query["cursor"] = cursor
        path = f"/api/v1/push/{quote(msg_id, safe='')}/deliveries?{urlencode(query)}"
        data = self._request("GET", path)
        return DeliveryPage(
            deliveries=[PushDelivery.from_dict(item) for item in data["deliveries"]],
            next_cursor=data.get("next_cursor") or "",
        )

    def push_to_alias(
        self,
        alias: str,
        title: str,
        body: str,
        priority: Optional[str] = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> PushResponse:
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
                target=PushTarget(aliases=[alias]),
            )
        )

    def push_to_device(
        self,
        device_id: str,
        title: str,
        body: str,
        priority: Optional[str] = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> PushResponse:
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
                target=PushTarget(device_ids=[device_id]),
            )
        )

    def push_to_tags(
        self,
        tags: Union[str, Sequence[str]],
        title: str,
        body: str,
        priority: Optional[str] = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> PushResponse:
        tag_list = [tags] if isinstance(tags, str) else list(tags)
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
                target=PushTarget(tags=tag_list),
            )
        )

    def broadcast(
        self,
        title: str,
        body: str,
        priority: Optional[str] = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> PushResponse:
        return self.push(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
                target=PushTarget(broadcast=True),
            )
        )

    def broadcast_async(
        self,
        title: str,
        body: str,
        priority: Optional[str] = Priority.HIGH,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> BroadcastJob:
        return self.submit_broadcast(
            PushRequest(
                title=title,
                body=body,
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
                target=PushTarget(broadcast=True),
            )
        )

    def submit_broadcast(self, req: Union[PushRequest, Dict[str, Any]]) -> BroadcastJob:
        """Accept a structured or templated broadcast, retaining one event ID across retries."""
        payload = req.to_dict() if isinstance(req, PushRequest) else dict(req)
        _validate_target(payload.get("target"))
        target = payload["target"]
        if target.get("broadcast") is not True or any(target.get(key) for key in ("aliases", "tags", "device_ids")):
            raise ValueError("Async broadcast requires a broadcast-only target")
        payload["event_id"] = (payload.get("event_id") or "").strip() or f"evt_{uuid.uuid4().hex}"
        return BroadcastJob.from_dict(self._request("POST", "/api/v1/broadcasts", payload))

    @staticmethod
    def _broadcast_path(msg_id: str) -> str:
        msg_id = msg_id.strip()
        if msg_id in ("", ".", ".."):
            raise ValueError("A message ID is required")
        return "/api/v1/broadcasts/" + quote(msg_id, safe="")

    def get_broadcast(self, msg_id: str) -> BroadcastJob:
        return BroadcastJob.from_dict(self._request("GET", self._broadcast_path(msg_id)))

    def retry_broadcast(self, msg_id: str) -> BroadcastJob:
        return BroadcastJob.from_dict(self._request("POST", self._broadcast_path(msg_id) + "/retry"))

    def push_template(
        self,
        template_code: str,
        vars: Optional[Dict[str, str]] = None,
        target: Optional[PushTarget] = None,
        priority: Optional[str] = None,
        deep_link: str = "",
        event_id: str = "",
        event_type: str = "",
        data: Optional[Dict[str, str]] = None,
        ttl_sec: int = 0,
    ) -> PushResponse:
        return self.push(
            PushRequest(
                template_code=template_code,
                vars=dict(vars) if vars else {},
                target=target if target is not None else PushTarget(),
                priority=priority,
                deep_link=deep_link,
                event_id=event_id,
                event_type=event_type,
                data=dict(data) if data else {},
                ttl_sec=ttl_sec,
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
    max_skew_sec: int = 300,
) -> bool:
    """Verifies X-MyPush-Signature ('sha256=<hex>') and timestamp freshness for custom MyPush Webhooks.

    By default enforces a +/-300s replay window (max_skew_sec=300).
    Pass max_skew_sec=0 to disable timestamp freshness checks.
    """
    if not secret or isinstance(timestamp, bool) or timestamp is None or not signature_header:
        return False
    ts_str = str(timestamp).strip()
    if not ts_str or ts_str == "0":
        return False
    if max_skew_sec > 0:
        try:
            ts_int = int(ts_str)
        except ValueError:
            return False
        if ts_int <= 0 or abs(time.time() - ts_int) > max_skew_sec:
            return False
    got = signature_header.strip()
    if got.lower().startswith("sha256="):
        got = got[7:]
    got = got.lower()
    if not got:
        return False
    body_bytes = raw_body if isinstance(raw_body, bytes) else raw_body.encode("utf-8")
    mac = hmac.new(secret.encode("utf-8"), f"{ts_str}.".encode("utf-8") + body_bytes, hashlib.sha256)
    return hmac.compare_digest(got, mac.hexdigest())
