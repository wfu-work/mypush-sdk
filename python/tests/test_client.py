import hashlib
import hmac
import json
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from mypush import (
    MyPushAPIError,
    MyPushClient,
    MyPushError,
    Priority,
    PushDelivery,
    PushRequest,
    PushTarget,
    verify_webhook_signature,
)


class _TestHandler(BaseHTTPRequestHandler):
    last_app_id = ""
    last_body = {}
    push_calls = 0
    fail_sequence = []
    delivery_payload = None

    def log_message(self, format, *args):
        return

    def broadcast_job(self, status):
        if (self.headers.get("X-App-Id") != "app_py" or
                self.headers.get("Authorization") != "Bearer mps_py_secret"):
            self.send_error(401)
            return
        self.send_response(200 if self.command == "GET" else 202)
        self.end_headers()
        self.wfile.write(json.dumps({
            "msg_id": "msg_job", "event_id": _TestHandler.keys[-1],
            "status": status, "matched_count": 40, "enqueued_count": 32,
            "next_retry_at": "2026-12-01T00:00:00Z", "extra": True,
        }).encode())

    def do_GET(self):
        if self.path == "/api/v1/broadcasts/msg_job":
            return self.broadcast_job("retrying")
        if self.path == "/api/v1/push/msg_1/deliveries?limit=2&cursor=d%2B1":
            if (self.headers.get("X-App-Id") != "app_py" or
                    self.headers.get("Authorization") != "Bearer mps_py_secret"):
                self.send_error(401)
                return
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b'{"deliveries":[{"id":"d2","status":"acked"}],"next_cursor":"d2"}')
            return
        if self.path == "/healthz":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(
                json.dumps({"ok": True, "version": "0.1.0", "online_sessions": 2, "uptime_sec": 45}).encode()
            )
            return
        self.send_response(404)
        self.end_headers()

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        if self.path == "/api/v1/broadcasts":
            _TestHandler.last_body = json.loads(raw)
            _TestHandler.keys.append(_TestHandler.last_body["event_id"])
            if len(_TestHandler.keys) == 1:
                self.send_response(503)
                self.end_headers()
                return
            return self.broadcast_job("queued")
        if self.path == "/api/v1/broadcasts/msg_job/retry":
            return self.broadcast_job("running")
        if self.path == "/api/v1/push":
            _TestHandler.target_mode = self.headers.get("X-MyPush-Target")
            _TestHandler.response_mode = self.headers.get("X-MyPush-Response")
            _TestHandler.push_calls += 1
            _TestHandler.keys.append(json.loads(raw).get("event_id"))
            if _TestHandler.fail_sequence:
                status, headers, payload = _TestHandler.fail_sequence.pop(0)
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                for k, v in headers.items():
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(json.dumps(payload).encode())
                return

            if self.headers.get("Authorization") != "Bearer mps_py_secret":
                self.send_response(401)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"code": "unauthorized", "message": "bad secret"}).encode())
                return
            _TestHandler.last_app_id = self.headers.get("X-App-Id", "")
            _TestHandler.last_body = json.loads(raw.decode("utf-8"))
            resp_body = {
                "msg_id": "msg_p1",
                "event_id": "evt_p1",
                "matched_count": 1,
                "online_sent": 1,
                "queued_count": 0,
            }
            if _TestHandler.delivery_payload is not None:
                resp_body["deliveries"] = _TestHandler.delivery_payload
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(resp_body).encode())
            return
        self.send_response(404)
        self.end_headers()


class MyPushPythonSDKTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), _TestHandler)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        _TestHandler.last_app_id = ""
        _TestHandler.last_body = {}
        _TestHandler.push_calls = 0
        _TestHandler.keys = []
        _TestHandler.fail_sequence = []
        _TestHandler.delivery_payload = None
        self.base = f"http://127.0.0.1:{self.port}"

    def test_invalid_target_never_reaches_network(self):
        cli = MyPushClient(self.base, "app_py", "mps_py_secret")
        for send in (
            lambda: cli.push({"title": "test"}),
            lambda: cli.push(PushRequest(title="test")),
            lambda: cli.push_to_tags([], "t", "b"),
            lambda: cli.push_to_tags(["  "], "t", "b"),
            lambda: cli.push_to_alias(" ", "t", "b"),
            lambda: cli.push_to_device("", "t", "b"),
            lambda: cli.push_template("tpl"),
            lambda: cli.push({"title": "test", "target": {"broadcast": True, "aliases": ["ops"]}}),
        ):
            with self.assertRaises(ValueError):
                send()
        self.assertEqual(_TestHandler.push_calls, 0)
        cli.broadcast("test", "body")
        self.assertEqual(_TestHandler.target_mode, "explicit")

    def test_broadcast_job(self):
        client = MyPushClient(self.base, "app_py", "mps_py_secret", retry_base_delay=0)
        job = client.broadcast_async("title", "body")
        self.assertTrue(job.event_id)
        self.assertEqual(_TestHandler.keys, [job.event_id, job.event_id])
        self.assertEqual(_TestHandler.last_body["target"], {"broadcast": True})
        self.assertEqual(job.status, "queued")
        status = client.get_broadcast(job.msg_id)
        self.assertEqual(status.enqueued_count, 32)
        self.assertEqual(status.status, "retrying")
        self.assertTrue(status.next_retry_at)
        self.assertEqual(client.retry_broadcast(job.msg_id).status, "running")
        job = client.submit_broadcast({"event_id": "persist", "template_code": "demo", "target": {"broadcast": True}})
        self.assertEqual(job.event_id, "persist")
        with self.assertRaises(ValueError):
            client.submit_broadcast({"target": {"broadcast": True, "aliases": ["qa"]}})
        with self.assertRaises(ValueError):
            client.get_broadcast("")

    def test_summary_and_delivery_page(self):
        cli = MyPushClient(self.base, "app_py", "mps_py_secret")
        cli.broadcast("title", "body")
        self.assertEqual(_TestHandler.response_mode, "summary")
        page = cli.list_deliveries("msg_1", "d+1", 2)
        self.assertEqual(page.next_cursor, "d2")
        self.assertEqual(page.deliveries[0].status, "acked")
        with self.assertRaises(ValueError):
            cli.list_deliveries("msg_1", limit=201)
        MyPushClient(self.base, "app_py", "mps_py_secret", inline_deliveries=True).broadcast("title", "body")
        self.assertIsNone(_TestHandler.response_mode)

    def test_push_shortcuts_health_and_auth_error(self):
        cli = MyPushClient(self.base, "app_py", "mps_py_secret")

        h = cli.health()
        self.assertTrue(h.ok)
        self.assertEqual(h.online_sessions, 2)

        resp = cli.push_to_alias(
            "admin",
            "训练完成",
            "模型已归档",
            priority=Priority.URGENT,
            deep_link="myapp://job/9",
            event_id="evt_alias_1",
            event_type="job.done",
            data={"job_id": "9"},
            ttl_sec=3600,
        )
        self.assertEqual(_TestHandler.last_app_id, "app_py")
        self.assertEqual(resp.msg_id, "msg_p1")
        self.assertEqual(_TestHandler.last_body["target"], {"aliases": ["admin"]})
        self.assertEqual(_TestHandler.last_body["event_id"], "evt_alias_1")
        self.assertEqual(_TestHandler.last_body["event_type"], "job.done")
        self.assertEqual(_TestHandler.last_body["data"], {"job_id": "9"})
        self.assertEqual(_TestHandler.last_body["ttl_sec"], 3600)

        cli.push_to_tags(
            ["ops", "prod"],
            "磁盘预警",
            "使用率 92%",
            priority=Priority.HIGH,
            event_type="alert.disk",
            ttl_sec=600,
        )
        self.assertEqual(_TestHandler.last_body["target"], {"tags": ["ops", "prod"]})
        self.assertEqual(_TestHandler.last_body["event_type"], "alert.disk")
        self.assertEqual(_TestHandler.last_body["ttl_sec"], 600)

        cli.broadcast(
            "维护通知",
            "今晚 23:00 升级",
            priority=Priority.NORMAL,
            deep_link="myapp://notice/1",
        )
        self.assertEqual(_TestHandler.last_body["target"], {"broadcast": True})
        self.assertEqual(_TestHandler.last_body["priority"], Priority.NORMAL)

        bad = MyPushClient(self.base, "app_py", "wrong_secret")
        with self.assertRaises(MyPushAPIError) as ctx:
            bad.push_to_device("dev_1", "hi", "body")
        self.assertIsInstance(ctx.exception, MyPushError)
        self.assertEqual(ctx.exception.status_code, 401)
        self.assertEqual(ctx.exception.code, "unauthorized")
        # 401 should NOT be retried
        self.assertEqual(_TestHandler.push_calls, 4)

    def test_template_priority_not_overridden(self):
        cli = MyPushClient(self.base, "app_py", "mps_py_secret")

        # Default PushRequest has priority=None and omits "priority" in wire payload
        req = PushRequest(template_code="nightly_ok", vars={"env": "prod"})
        self.assertIsNone(req.priority)
        self.assertNotIn("priority", req.to_dict())

        cli.push_template("nightly_ok", {"env": "prod"}, target=PushTarget(tags=["ops"]))
        self.assertEqual(_TestHandler.last_body["template_code"], "nightly_ok")
        self.assertEqual(_TestHandler.last_body["vars"], {"env": "prod"})
        self.assertNotIn("priority", _TestHandler.last_body)

        # Explicit priority override is still forwarded
        cli.push_template(
            "nightly_ok",
            {"env": "prod"},
            target=PushTarget(tags=["ops"]),
            priority=Priority.URGENT,
            event_id="evt_tpl_override",
            ttl_sec=120,
        )
        self.assertEqual(_TestHandler.last_body["priority"], Priority.URGENT)
        self.assertEqual(_TestHandler.last_body["event_id"], "evt_tpl_override")
        self.assertEqual(_TestHandler.last_body["ttl_sec"], 120)

    def test_webhook_hmac_and_replay_window(self):
        raw = b'{"msg_id":"msg_1","title":"ok"}'
        now_ts = int(time.time())
        fresh_sig = "sha256=" + hmac.new(b"whsec_py", f"{now_ts}.".encode() + raw, hashlib.sha256).hexdigest()
        self.assertTrue(verify_webhook_signature("whsec_py", now_ts, raw, fresh_sig))
        self.assertTrue(verify_webhook_signature("whsec_py", str(now_ts), raw.decode(), fresh_sig))
        self.assertFalse(verify_webhook_signature("whsec_py", now_ts, raw, "sha256=bad"))

        # Expired replay timestamp rejected by default +/-300s window
        stale_ts = now_ts - 600
        stale_sig = "sha256=" + hmac.new(b"whsec_py", f"{stale_ts}.".encode() + raw, hashlib.sha256).hexdigest()
        self.assertFalse(verify_webhook_signature("whsec_py", stale_ts, raw, stale_sig))

        # Far-future timestamp also rejected
        future_ts = now_ts + 600
        future_sig = "sha256=" + hmac.new(b"whsec_py", f"{future_ts}.".encode() + raw, hashlib.sha256).hexdigest()
        self.assertFalse(verify_webhook_signature("whsec_py", future_ts, raw, future_sig))

        # max_skew_sec=0 disables window check for tests/backwards compatibility
        self.assertTrue(verify_webhook_signature("whsec_py", stale_ts, raw, stale_sig, max_skew_sec=0))
        self.assertFalse(verify_webhook_signature("whsec_py", "not-a-timestamp", raw, stale_sig))

    def test_retry_on_429_retry_after_and_5xx(self):
        _TestHandler.fail_sequence = [
            (429, {"Retry-After": "0.02"}, {"code": "rate_limited", "message": "slow down"}),
            (503, {}, {"code": "unavailable", "message": "try again"}),
        ]
        cli = MyPushClient(self.base, "app_py", "mps_py_secret", max_retries=2, retry_base_delay=0.01)
        start = time.monotonic()
        resp = cli.push_to_alias("admin", "Retry OK", "Succeeded on attempt 3")
        elapsed = time.monotonic() - start

        self.assertEqual(resp.msg_id, "msg_p1")
        self.assertEqual(_TestHandler.push_calls, 3)
        self.assertTrue(_TestHandler.keys[0])
        self.assertEqual(len(set(_TestHandler.keys)), 1)
        request = {"title": "Next", "target": {"broadcast": True}}
        cli.push(request)
        self.assertNotEqual(_TestHandler.keys[0], _TestHandler.keys[3])
        self.assertNotIn("event_id", request)
        self.assertGreaterEqual(elapsed, 0.018)

    def test_full_delivery_parsing_and_partial_defaults(self):
        _TestHandler.delivery_payload = [
            {
                "id": "dlv_1",
                "msg_id": "msg_p1",
                "event_id": "evt_p1",
                "event_type": "build.done",
                "app_id": "app_py",
                "app_name": "CI Bot",
                "device_id": "dev_42",
                "device_label": "Pixel 9",
                "route_id": "rt_9",
                "mode": "wss_live",
                "priority": "high",
                "title": "构建完成",
                "body": "产物已上传",
                "deep_link": "myapp://build/42",
                "seq": 108,
                "status": "acked",
                "ack_latency_ms": 47,
                "error": "",
                "created_at": "2026-04-01T10:00:00Z",
                "updated_at": "2026-04-01T10:00:01Z",
            },
            {
                "id": "dlv_partial",
                "mode": "offline_inbox",
                "status": "queued",
            },
        ]
        cli = MyPushClient(self.base, "app_py", "mps_py_secret")
        resp = cli.push_to_alias("admin", "构建完成", "产物已上传")
        self.assertEqual(len(resp.deliveries), 2)

        d0 = resp.deliveries[0]
        self.assertIsInstance(d0, PushDelivery)
        self.assertEqual(d0.app_id, "app_py")
        self.assertEqual(d0.app_name, "CI Bot")
        self.assertEqual(d0.route_id, "rt_9")
        self.assertEqual(d0.title, "构建完成")
        self.assertEqual(d0.body, "产物已上传")
        self.assertEqual(d0.deep_link, "myapp://build/42")
        self.assertEqual(d0.ack_latency_ms, 47)
        self.assertEqual(d0.created_at, "2026-04-01T10:00:00Z")
        self.assertEqual(d0.updated_at, "2026-04-01T10:00:01Z")

        d1 = resp.deliveries[1]
        self.assertEqual(d1.id, "dlv_partial")
        self.assertEqual(d1.app_id, "")
        self.assertEqual(d1.ack_latency_ms, 0)

    def test_url_error_wrapped_into_mypush_error(self):
        # Connect to an unreachable local port with 0 retries
        cli = MyPushClient("http://127.0.0.1:1", "app_py", "mps_py_secret", timeout=0.5, max_retries=0)
        with self.assertRaises(MyPushError) as ctx:
            cli.health()
        self.assertNotIsInstance(ctx.exception, MyPushAPIError)
        self.assertIn("mypush request failed", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
