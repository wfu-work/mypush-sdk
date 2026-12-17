import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import { createHmac } from "node:crypto";
import { MyPushClient, MyPushAPIError, Priority, verifyWebhookSignature } from "../index.mjs";

test("MyPushClient push, template, health, auth error, and webhook HMAC verification", async () => {
  let lastAppId = "";
  let lastBody = null;

  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const raw = Buffer.concat(chunks).toString("utf8");

    if (req.url === "/healthz") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, version: "0.1.0", online_sessions: 3, uptime_sec: 90 }));
      return;
    }
    if (req.url === "/api/v1/push") {
      if (req.headers.authorization !== "Bearer mps_node_secret") {
        res.writeHead(401, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ code: "unauthorized", message: "bad secret" }));
        return;
      }
      lastAppId = req.headers["x-app-id"];
      lastBody = JSON.parse(raw);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ msg_id: "msg_n1", event_id: "evt_n1", matched_count: 1, online_sent: 1, queued_count: 0 }));
      return;
    }
    res.writeHead(404);
    res.end();
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    const cli = new MyPushClient({ serverUrl: baseUrl, appId: "app_node", appSecret: "mps_node_secret" });

    const h = await cli.health();
    assert.equal(h.ok, true);
    assert.equal(h.online_sessions, 3);

    const res1 = await cli.pushToAlias("admin", {
      title: "部署完成",
      body: "生产集群已更新",
      priority: Priority.HIGH,
      deepLink: "myapp://deploy/1",
    });
    assert.equal(lastAppId, "app_node");
    assert.equal(res1.msg_id, "msg_n1");
    assert.deepEqual(lastBody.target, { aliases: ["admin"] });

    await cli.pushTemplate("alert_cpu", { host: "node-1" }, { tags: ["ops"] });
    assert.equal(lastBody.template_code, "alert_cpu");
    assert.deepEqual(lastBody.vars, { host: "node-1" });

    const bad = new MyPushClient({ serverUrl: baseUrl, appId: "app_node", appSecret: "wrong" });
    await assert.rejects(
      () => bad.pushToDevice("dev_1", { title: "hi", body: "test" }),
      (err) => err instanceof MyPushAPIError && err.statusCode === 401 && err.code === "unauthorized"
    );

    // Webhook HMAC verification
    const payload = JSON.stringify({ msg_id: "msg_1", title: "ok" });
    const ts = "1797400000";
    const sig = "sha256=" + createHmac("sha256", "whsec_123").update(`${ts}.${payload}`).digest("hex");
    assert.equal(verifyWebhookSignature("whsec_123", ts, payload, sig), true);
    assert.equal(verifyWebhookSignature("whsec_123", ts, payload, "sha256=deadbeef"), false);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
