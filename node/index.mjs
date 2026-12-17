import { createHmac, timingSafeEqual } from "node:crypto";

export const Priority = Object.freeze({
  NORMAL: "normal",
  HIGH: "high",
  URGENT: "urgent",
});

export class MyPushAPIError extends Error {
  constructor(statusCode, code, message) {
    super(code ? `mypush api error (${statusCode} ${code}): ${message}` : `mypush api error (${statusCode}): ${message}`);
    this.name = "MyPushAPIError";
    this.statusCode = statusCode;
    this.code = code || "";
    this.apiMessage = message || "";
  }
}

export class MyPushClient {
  /**
   * @param {object} opts
   * @param {string} opts.serverUrl
   * @param {string} opts.appId
   * @param {string} opts.appSecret
   * @param {number} [opts.timeoutMs=10000]
   * @param {typeof fetch} [opts.fetchImpl]
   */
  constructor({ serverUrl, appId, appSecret, timeoutMs = 10000, fetchImpl = globalThis.fetch }) {
    if (!serverUrl || !appId || !appSecret) {
      throw new Error("MyPushClient requires serverUrl, appId, and appSecret");
    }
    this.serverUrl = String(serverUrl).trim().replace(/\/+$/, "");
    this.appId = String(appId).trim();
    this.appSecret = String(appSecret).trim();
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  /**
   * Sends a structured push notification to POST /api/v1/push.
   * @param {object} req
   */
  async push(req) {
    const resp = await this.fetchImpl(`${this.serverUrl}/api/v1/push`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-App-Id": this.appId,
        Authorization: `Bearer ${this.appSecret}`,
      },
      body: JSON.stringify(req),
      signal: AbortSignal.timeout(this.timeoutMs),
    });
    const text = await resp.text();
    let parsed = null;
    if (text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        parsed = null;
      }
    }
    if (!resp.ok) {
      throw new MyPushAPIError(resp.status, parsed?.code || "", parsed?.message || text.trim());
    }
    return parsed;
  }

  /**
   * Sends a push notification to all devices bound to a user alias.
   */
  async pushToAlias(alias, { title, body, priority = Priority.HIGH, deepLink = "", eventId = "", eventType = "", data = undefined }) {
    return this.push({
      event_id: eventId || undefined,
      event_type: eventType || undefined,
      title,
      body,
      priority,
      deep_link: deepLink || undefined,
      data,
      target: { aliases: [alias] },
    });
  }

  /**
   * Sends a push notification to a specific registered device ID.
   */
  async pushToDevice(deviceId, { title, body, priority = Priority.HIGH, deepLink = "", eventId = "", eventType = "", data = undefined }) {
    return this.push({
      event_id: eventId || undefined,
      event_type: eventType || undefined,
      title,
      body,
      priority,
      deep_link: deepLink || undefined,
      data,
      target: { device_ids: [deviceId] },
    });
  }

  /**
   * Sends a push rendered by a server-managed template code and variable map.
   */
  async pushTemplate(templateCode, vars, target = { broadcast: true }, extra = {}) {
    return this.push({
      template_code: templateCode,
      vars: vars || {},
      target,
      ...extra,
    });
  }

  /**
   * Checks GET /healthz on the configured MyPush server.
   */
  async health() {
    const resp = await this.fetchImpl(`${this.serverUrl}/healthz`, {
      method: "GET",
      signal: AbortSignal.timeout(this.timeoutMs),
    });
    const text = await resp.text();
    if (!resp.ok) {
      throw new MyPushAPIError(resp.status, "", text.trim());
    }
    return JSON.parse(text);
  }
}

/**
 * Verifies MyPush custom Webhook HMAC-SHA256 signature headers:
 * X-MyPush-Timestamp + X-MyPush-Signature ("sha256=<hex>").
 */
export function verifyWebhookSignature(secret, timestamp, rawBody, signatureHeader) {
  if (!secret || !timestamp || !signatureHeader) {
    return false;
  }
  const got = String(signatureHeader).trim().replace(/^sha256=/i, "").toLowerCase();
  const bodyBuf = Buffer.isBuffer(rawBody) ? rawBody : Buffer.from(String(rawBody), "utf8");
  const want = createHmac("sha256", secret)
    .update(`${timestamp}.`)
    .update(bodyBuf)
    .digest("hex");
  const a = Buffer.from(got, "utf8");
  const b = Buffer.from(want, "utf8");
  return a.length === b.length && timingSafeEqual(a, b);
}
