import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import { createHmac } from "node:crypto";
import { MyPushClient, MyPushAPIError, Priority, verifyWebhookSignature } from "../index.mjs";

function signWebhook(secret, ts, body) {
  return "sha256=" + createHmac("sha256", secret).update(`${ts}.${body}`).digest("hex");
}

test("MyPushClient push, shortcuts, template priority, health, auth error, and full deliveries", async () => {
  let lastAppId = "";
  let lastBody = null;
  let pushCalls = 0;

  const fullDelivery = {
    id: "dlv_n1",
    msg_id: "msg_n1",
    event_id: "evt_n1",
    event_type: "deploy.done",
    app_id: "app_node",
    app_name: "Deploy Bot",
    device_id: "dev_99",
    device_label: "OnePlus 13",
    route_id: "rt_7",
    mode: "wss_live",
    priority: "high",
    title: "部署完成",
    body: "生产集群已更新",
    deep_link: "myapp://deploy/1",
    seq: 42,
    status: "acked",
    ack_latency_ms: 29,
    error: "",
    created_at: "2026-04-01T08:00:00Z",
    updated_at: "2026-04-01T08:00:01Z",
  };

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
      pushCalls += 1;
      if (req.headers.authorization !== "Bearer mps_node_secret") {
        res.writeHead(401, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ code: "unauthorized", message: "bad secret" }));
        return;
      }
      lastAppId = req.headers["x-app-id"];
      lastBody = JSON.parse(raw);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify({
          msg_id: "msg_n1",
          event_id: "evt_n1",
          matched_count: 1,
          online_sent: 1,
          queued_count: 0,
          deliveries: [fullDelivery],
        })
      );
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
      eventId: "evt_deploy_1",
      eventType: "deploy.done",
      ttlSec: 1800,
      data: { env: "prod" },
    });
    assert.equal(lastAppId, "app_node");
    assert.equal(res1.msg_id, "msg_n1");
    assert.deepEqual(lastBody.target, { aliases: ["admin"] });
    assert.equal(lastBody.ttl_sec, 1800);
    assert.equal(lastBody.event_id, "evt_deploy_1");
    assert.equal(lastBody.event_type, "deploy.done");
    assert.deepEqual(lastBody.data, { env: "prod" });

    // Verify all 9 expanded PushDelivery fields are preserved
    assert.equal(res1.deliveries.length, 1);
    const d = res1.deliveries[0];
    assert.equal(d.app_id, "app_node");
    assert.equal(d.app_name, "Deploy Bot");
    assert.equal(d.route_id, "rt_7");
    assert.equal(d.title, "部署完成");
    assert.equal(d.body, "生产集群已更新");
    assert.equal(d.deep_link, "myapp://deploy/1");
    assert.equal(d.ack_latency_ms, 29);
    assert.equal(d.created_at, "2026-04-01T08:00:00Z");
    assert.equal(d.updated_at, "2026-04-01T08:00:01Z");

    // pushTemplate must omit priority unless explicitly specified
    await cli.pushTemplate("alert_cpu", { host: "node-1" }, { tags: ["ops"] });
    assert.equal(lastBody.template_code, "alert_cpu");
    assert.deepEqual(lastBody.vars, { host: "node-1" });
    assert.equal("priority" in lastBody, false);

    // pushTemplate allows explicit priority + optional metadata
    await cli.pushTemplate("alert_cpu", { host: "node-1" }, { tags: ["ops"] }, {
      priority: Priority.URGENT,
      ttlSec: 300,
      eventId: "evt_tpl_1",
    });
    assert.equal(lastBody.priority, Priority.URGENT);
    assert.equal(lastBody.ttl_sec, 300);
    assert.equal(lastBody.event_id, "evt_tpl_1");

    // pushToTags and broadcast helpers
    await cli.pushToTags(["ops", "sre"], {
      title: "CPU 飙升",
      body: "node-1 负载 > 95%",
      priority: Priority.URGENT,
      ttlSec: 600,
    });
    assert.deepEqual(lastBody.target, { tags: ["ops", "sre"] });
    assert.equal(lastBody.priority, Priority.URGENT);
    assert.equal(lastBody.ttl_sec, 600);

    await cli.broadcast({
      title: "全员通知",
      body: "系统将于 23:00 维护",
      priority: Priority.NORMAL,
      deepLink: "myapp://notice/9",
    });
    assert.deepEqual(lastBody.target, { broadcast: true });
    assert.equal(lastBody.priority, Priority.NORMAL);
    assert.equal(lastBody.deep_link, "myapp://notice/9");

    // 401 should fail immediately without retries
    const callsBeforeAuthFail = pushCalls;
    const bad = new MyPushClient({ serverUrl: baseUrl, appId: "app_node", appSecret: "wrong" });
    await assert.rejects(
      () => bad.pushToDevice("dev_1", { title: "hi", body: "test" }),
      (err) => err instanceof MyPushAPIError && err.statusCode === 401 && err.code === "unauthorized"
    );
    assert.equal(pushCalls, callsBeforeAuthFail + 1);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});

test("verifyWebhookSignature enforces HMAC and +/-300s replay window", () => {
  const payload = JSON.stringify({ msg_id: "msg_1", title: "ok" });
  const nowTs = Math.floor(Date.now() / 1000);
  const freshSig = signWebhook("whsec_123", nowTs, payload);

  assert.equal(verifyWebhookSignature("whsec_123", String(nowTs), payload, freshSig), true);
  assert.equal(verifyWebhookSignature("whsec_123", nowTs, Buffer.from(payload, "utf8"), freshSig), true);
  assert.equal(verifyWebhookSignature("whsec_123", nowTs, payload, "sha256=deadbeef"), false);

  // Expired replay rejected by default 300s window
  const staleTs = nowTs - 600;
  const staleSig = signWebhook("whsec_123", staleTs, payload);
  assert.equal(verifyWebhookSignature("whsec_123", staleTs, payload, staleSig), false);

  // Far-future timestamp rejected by default 300s window
  const futureTs = nowTs + 600;
  const futureSig = signWebhook("whsec_123", futureTs, payload);
  assert.equal(verifyWebhookSignature("whsec_123", futureTs, payload, futureSig), false);

  // maxSkewSec = 0 disables window check
  assert.equal(verifyWebhookSignature("whsec_123", staleTs, payload, staleSig, 0), true);
  assert.equal(verifyWebhookSignature("whsec_123", "not-a-ts", payload, staleSig), false);
});

test("MyPushClient retries on 429 Retry-After, 5xx, and transient fetch errors", async () => {
  let attempts = 0;
  const keys = [];
  const server = http.createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    keys.push(JSON.parse(raw).event_id);
    attempts += 1;
    if (attempts === 1) {
      res.writeHead(429, { "Content-Type": "application/json", "Retry-After": "0.02" });
      res.end(JSON.stringify({ code: "rate_limited", message: "slow down" }));
      return;
    }
    if (attempts === 2) {
      res.writeHead(502, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ code: "bad_gateway", message: "upstream hiccup" }));
      return;
    }
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ msg_id: "msg_retry_ok", event_id: "evt_r1", matched_count: 1, online_sent: 1, queued_count: 0 }));
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    const cli = new MyPushClient({
      serverUrl: baseUrl,
      appId: "app_node",
      appSecret: "mps_node_secret",
      maxRetries: 2,
      retryBaseDelayMs: 10,
    });
    const start = Date.now();
    const res = await cli.pushToAlias("admin", { title: "Retry", body: "Should succeed" });
    const elapsed = Date.now() - start;

    assert.equal(res.msg_id, "msg_retry_ok");
    assert.equal(attempts, 3);
    assert.ok(keys[0]);
    assert.equal(new Set(keys).size, 1);
    const req = { title: "Next", target: { broadcast: true } };
    await cli.push(req);
    assert.notEqual(keys[0], keys[3]);
    assert.equal("event_id" in req, false);
    assert.ok(elapsed >= 15, `expected Retry-After delay >= 15ms, got ${elapsed}ms`);

    // Transient fetch network error retry
    let fetchCalls = 0;
    const flakyCli = new MyPushClient({
      serverUrl: "https://push.example.com",
      appId: "app_node",
      appSecret: "mps_node_secret",
      maxRetries: 1,
      retryBaseDelayMs: 5,
      fetchImpl: async () => {
        fetchCalls += 1;
        if (fetchCalls === 1) {
          throw new TypeError("fetch failed: ECONNRESET");
        }
        return new Response(JSON.stringify({ ok: true, version: "0.1.0", online_sessions: 1, uptime_sec: 10 }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      },
    });
    const health = await flakyCli.health();
    assert.equal(health.ok, true);
    assert.equal(fetchCalls, 2);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});

test("summary mode, authenticated delivery cursor and inline compatibility", async () => {
  const calls = [];
  const opts = {
    serverUrl: "https://example.test", appId: "app", appSecret: "secret", maxRetries: 0,
    fetchImpl: async (url, req) => {
      calls.push({ url: new URL(url), ...req });
      return new Response(JSON.stringify(req.method === "GET"
        ? { deliveries: [{ id: "d2" }], next_cursor: "d2" }
        : { msg_id: "msg_1", matched_count: 4 }));
    },
  };
  const c = new MyPushClient(opts);
  const receipt = await c.broadcast({ title: "title" });
  assert.equal(calls[0].headers["X-MyPush-Response"], "summary");
  const page = await c.listDeliveries(receipt.msg_id, { cursor: "d+1", limit: 2 });
  assert.equal(calls[1].url.pathname, "/api/v1/push/msg_1/deliveries");
  assert.equal(calls[1].url.searchParams.get("cursor"), "d+1");
  assert.equal(calls[1].url.searchParams.get("limit"), "2");
  assert.equal(calls[1].headers["X-App-Id"], "app");
  assert.equal(calls[1].headers.Authorization, "Bearer secret");
  assert.equal(page.deliveries[0].id, "d2");
  assert.equal(page.next_cursor, "d2");
  await assert.rejects(c.listDeliveries("msg_1", { limit: 201 }), RangeError);
  await new MyPushClient({ ...opts, inlineDeliveries: true }).broadcast({ title: "title" });
  assert.equal(calls[2].headers["X-MyPush-Response"], undefined);
});

test("durable broadcast submission, retry identity and progress", async () => {
  const calls = [];
  const sdk = new MyPushClient({
    serverUrl: "https://example.test", appId: "a", appSecret: "s", retryBaseDelayMs: 0,
    fetchImpl: async (url, options) => {
      calls.push({ url: new URL(url).pathname, ...options });
      if (calls.length === 1) return new Response("retry", { status: 503 });
      return new Response(JSON.stringify({
        msg_id: "msg_job", event_id: "e", status: "running", enqueued_count: 32,
      }), { status: options.method === "GET" ? 200 : 202 });
    },
  });
  const job = await sdk.broadcastAsync({ title: "title", body: "body" });
  assert.equal(calls.length, 2);
  assert.equal(calls[0].url, "/api/v1/broadcasts");
  assert.equal(calls[0].body, calls[1].body);
  assert.ok(JSON.parse(calls[0].body).event_id);
  assert.deepEqual(JSON.parse(calls[0].body).target, { broadcast: true });
  assert.equal((await sdk.getBroadcast(job.msg_id)).enqueued_count, 32);
  assert.equal(calls[2].url, "/api/v1/broadcasts/msg_job");
  assert.equal(calls[2].method, "GET");
  await sdk.retryBroadcast(job.msg_id);
  assert.equal(calls[3].url, "/api/v1/broadcasts/msg_job/retry");
  assert.equal(calls[3].method, "POST");
  await sdk.submitBroadcast({ event_id: "stable", template_code: "notice", target: { broadcast: true } });
  assert.equal(JSON.parse(calls[4].body).event_id, "stable");
  for (const call of calls) {
    assert.equal(call.headers.Authorization, "Bearer s");
    assert.equal(call.headers["X-App-Id"], "a");
  }
  await assert.rejects(sdk.submitBroadcast({ target: { broadcast: true, tags: ["qa"] } }), TypeError);
  await assert.rejects(sdk.getBroadcast(""), TypeError);
});

test("empty and ambiguous targets fail locally", async () => {
  let calls = 0;
  const client = new MyPushClient({
    serverUrl: "https://example.test", appId: "a", appSecret: "s",
    fetchImpl: async (_, req) => {
      calls++;
      assert.equal(req.headers["X-MyPush-Target"], "explicit");
      return new Response(JSON.stringify({ msg_id: "msg" }));
    },
  });
  const opts = { title: "test", body: "text" };
  await assert.rejects(client.push(opts), TypeError);
  await assert.rejects(client.pushToTags([], opts), TypeError);
  await assert.rejects(client.pushToTags(["  "], opts), TypeError);
  await assert.rejects(client.pushToAlias("", opts), TypeError);
  await assert.rejects(client.pushToDevice("  ", opts), TypeError);
  await assert.rejects(client.pushTemplate("tpl", {}), TypeError);
  await assert.rejects(client.push({ ...opts, target: { broadcast: true, aliases: ["qa"] } }), TypeError);
  assert.equal(calls, 0);
  await client.broadcast(opts);
  assert.equal(calls, 1);
});
