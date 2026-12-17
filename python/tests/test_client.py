import hashlib
import hmac
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from mypush import (
    MyPushAPIError,
    MyPushClient,
    Priority,
    PushTarget,
    verify_webhook_signature,
)


class _TestHandler(BaseHTTPRequestHandler):
    last_app_id = ""
    last_body = {}

    def log_message(self, format, *args):
        return

    def do_GET(self):
        if self.path == "/healthz":
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"ok": True, "version": "0.1.0", "online_sessions": 2, "uptime_sec": 45}).encode())
            return
        self.send_response(404)
        self.end_headers()

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        if self.path == "/api/v1/push":
            if self.headers.get("Authorization") != "Bearer mps_py_secret":
                self.send_response(401)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps({"code": "unauthorized", "message": "bad secret"}).encode())
                return
            _TestHandler.last_app_id = self.headers.get("X-App-Id", "")
            _TestHandler.last_body = json.loads(raw.decode("utf-8"))
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(
                json.dumps({"msg_id": "msg_p1", "event_id": "evt_p1", "matched_count": 1, "online_sent": 1}).encode()
            )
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

    def test_push_template_health_error_and_webhook_hmac(self):
        base = f"http://127.0.0.1:{self.port}"
        cli = MyPushClient(base, "app_py", "mps_py_secret")

        h = cli.health()
        self.assertTrue(h.ok)
        self.assertEqual(h.online_sessions, 2)

        resp = cli.push_to_alias("admin", "训练完成", "模型已归档", priority=Priority.URGENT, deep_link="myapp://job/9")
        self.assertEqual(_TestHandler.last_app_id, "app_py")
        self.assertEqual(resp.msg_id, "msg_p1")
        self.assertEqual(_TestHandler.last_body["target"], {"aliases": ["admin"]})

        cli.push_template("nightly_ok", {"env": "prod"}, target=PushTarget(tags=["ops"]))
        self.assertEqual(_TestHandler.last_body["template_code"], "nightly_ok")
        self.assertEqual(_TestHandler.last_body["vars"], {"env": "prod"})

        bad = MyPushClient(base, "app_py", "wrong_secret")
        with self.assertRaises(MyPushAPIError) as ctx:
            bad.push_to_device("dev_1", "hi", "body")
        self.assertEqual(ctx.exception.status_code, 401)
        self.assertEqual(ctx.exception.code, "unauthorized")

        raw = b'{"msg_id":"msg_1","title":"ok"}'
        ts = 1797400000
        sig = "sha256=" + hmac.new(b"whsec_py", f"{ts}.".encode() + raw, hashlib.sha256).hexdigest()
        self.assertTrue(verify_webhook_signature("whsec_py", ts, raw, sig))
        self.assertFalse(verify_webhook_signature("whsec_py", ts, raw, "sha256=bad"))


if __name__ == "__main__":
    unittest.main()
