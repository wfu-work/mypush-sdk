import { createHmac, randomUUID, timingSafeEqual } from "node:crypto";

export const Priority = Object.freeze({
  NORMAL: "normal",
  HIGH: "high",
  URGENT: "urgent",
});

export class MyPushAPIError extends Error {
  constructor(statusCode, code, message, retryAfterMs = null) {
    super(code ? `mypush api error (${statusCode} ${code}): ${message}` : `mypush api error (${statusCode}): ${message}`);
    this.name = "MyPushAPIError";
    this.statusCode = statusCode;
    this.code = code || "";
    this.apiMessage = message || "";
    this.retryAfterMs = retryAfterMs;
  }
}

function shouldRetryStatus(statusCode) {
  return statusCode === 429 || (statusCode >= 500 && statusCode <= 599);
}

function parseRetryAfterMs(headerVal) {
  if (headerVal === null || headerVal === undefined) {
    return null;
  }
  const raw = String(headerVal).trim();
  if (!raw) {
    return null;
  }
  if (/^\d+(?:\.\d+)?$/.test(raw)) {
    const secs = Number(raw);
    if (Number.isFinite(secs)) {
      return Math.max(0, Math.round(secs * 1000));
    }
  }
  const parsedDate = Date.parse(raw);
  if (Number.isFinite(parsedDate)) {
    return Math.max(0, parsedDate - Date.now());
  }
  return null;
}

function sleep(ms) {
  if (ms <= 0) {
    return Promise.resolve();
  }
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function buildShortcutPayload(
  target,
  { title, body, priority = Priority.HIGH, deepLink = "", eventId = "", eventType = "", ttlSec = 0, data = undefined }
) {
  return {
    event_id: eventId || undefined,
    event_type: eventType || undefined,
    title,
    body,
    priority: priority || undefined,
    deep_link: deepLink || undefined,
    ttl_sec: ttlSec > 0 ? ttlSec : undefined,
    data,
    target,
  };
}

function validateTarget(target) {
  if (!target || typeof target !== "object" || Array.isArray(target)) {
    throw new TypeError("An explicit push target is required");
  }
  const keys = ["aliases", "device_ids", "tags"];
  let count = 0;
  for (const key of keys) {
    if (!(key in target)) continue;
    const values = target[key];
    if (!Array.isArray(values) || values.some(v => typeof v !== "string" || !v.trim())) {
      throw new TypeError("Target selectors must contain non-blank strings");
    }
    count += values.length;
  }
  if (Object.keys(target).some(k => k !== "broadcast" && !keys.includes(k)) ||
      ("broadcast" in target && typeof target.broadcast !== "boolean") ||
      (target.broadcast === true) === (count > 0)) {
    throw new TypeError("Provide a non-empty target or only broadcast=true");
  }
}

export class MyPushClient {
  /**
   * @param {object} opts
   * @param {string} opts.serverUrl
   * @param {string} opts.appId
   * @param {string} opts.appSecret
   * @param {number} [opts.timeoutMs=10000]
   * @param {number} [opts.maxRetries=2]
   * @param {number} [opts.retryBaseDelayMs=300]
   * @param {boolean} [opts.inlineDeliveries=false] Request legacy push details.
   * @param {typeof fetch} [opts.fetchImpl]
   */
  constructor({
    serverUrl,
    appId,
    appSecret,
    timeoutMs = 10000,
    maxRetries = 2,
    retryBaseDelayMs = 300,
    inlineDeliveries = false,
    fetchImpl = globalThis.fetch,
  }) {
    if (!serverUrl || !String(serverUrl).trim() || !appId || !String(appId).trim() || !appSecret || !String(appSecret).trim()) {
      throw new Error("MyPushClient requires serverUrl, appId, and appSecret");
    }
    this.serverUrl = String(serverUrl).trim().replace(/\/+$/, "");
    this.appId = String(appId).trim();
    this.appSecret = String(appSecret).trim();
    this.timeoutMs = timeoutMs;
    this.maxRetries = Math.max(0, Number.isFinite(maxRetries) ? Math.floor(maxRetries) : 2);
    this.retryBaseDelayMs = Math.max(0, Number.isFinite(retryBaseDelayMs) ? retryBaseDelayMs : 300);
    this.inlineDeliveries = inlineDeliveries;
    this.fetchImpl = fetchImpl;
  }

  _retryDelayMs(attempt, retryAfterMs = null) {
    if (retryAfterMs !== null && retryAfterMs !== undefined) {
      return Math.max(0, retryAfterMs);
    }
    return this.retryBaseDelayMs * (2 ** attempt);
  }

  async _requestJson(path, { method, headers = {}, body = undefined }) {
    const url = `${this.serverUrl}${path}`;
    for (let attempt = 0; attempt <= this.maxRetries; attempt++) {
      let resp;
      try {
        resp = await this.fetchImpl(url, {
          method,
          headers,
          body,
          signal: AbortSignal.timeout(this.timeoutMs),
        });
      } catch (err) {
        if (attempt < this.maxRetries) {
          await sleep(this._retryDelayMs(attempt));
          continue;
        }
        throw err;
      }

      const text = await resp.text();
      let parsed = null;
      if (text) {
        try {
          parsed = JSON.parse(text);
        } catch {
          parsed = null;
        }
      }

      if (resp.ok) {
        return parsed ?? {};
      }

      const retryAfterHeader = typeof resp.headers?.get === "function" ? resp.headers.get("retry-after") : null;
      const retryAfterMs = parseRetryAfterMs(retryAfterHeader);
      if (shouldRetryStatus(resp.status) && attempt < this.maxRetries) {
        await sleep(this._retryDelayMs(attempt, retryAfterMs));
        continue;
      }
      throw new MyPushAPIError(resp.status, parsed?.code || "", parsed?.message || text.trim(), retryAfterMs);
    }
    throw new Error("MyPush request failed after retries");
  }

  /**
   * Sends a structured push notification to POST /api/v1/push.
   * @param {object} req
   */
  async push(req) {
    validateTarget(req.target);
    return this._requestJson("/api/v1/push", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-MyPush-Target": "explicit",
        ...(!this.inlineDeliveries && { "X-MyPush-Response": "summary" }),
        "X-App-Id": this.appId,
        Authorization: `Bearer ${this.appSecret}`,
      },
      body: JSON.stringify({ ...req, event_id: req.event_id?.trim() || `evt_${randomUUID()}` }),
    });
  }

  /** Submit a durable all-device broadcast. The receipt's msg_id identifies the job. */
  async broadcastAsync(opts) {
    return this.submitBroadcast(buildShortcutPayload({ broadcast: true }, opts));
  }

  /** Submit a structured broadcast, including template variables if needed. */
  async submitBroadcast(req) {
    validateTarget(req.target);
    const t = req.target;
    if (t?.broadcast !== true || t.aliases?.length || t.tags?.length || t.device_ids?.length) {
      throw new TypeError("Async broadcast requires a broadcast-only target");
    }
    const body = JSON.stringify({ ...req, event_id: req.event_id?.trim() || `evt_${randomUUID()}` });
    return this._broadcastRequest("POST", "", body);
  }

  async getBroadcast(msgId) {
    return this._broadcastRequest("GET", msgId);
  }

  async retryBroadcast(msgId) {
    return this._broadcastRequest("POST", msgId);
  }

  async _broadcastRequest(method, msgId, body) {
    let path = "/api/v1/broadcasts";
    const headers = { "X-App-Id": this.appId, Authorization: `Bearer ${this.appSecret}` };
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
    } else {
      const id = typeof msgId === "string" ? msgId.trim() : "";
      if (!id || id === "." || id === "..") throw new TypeError("A message ID is required");
      path += "/" + encodeURIComponent(id) + (method === "POST" ? "/retry" : "");
    }
    const job = await this._requestJson(path, { method, headers, body });
    if (!job.msg_id || !job.status) throw new Error("Incomplete broadcast job response");
    return job;
  }

  /** Read one page. Pass next_cursor back as cursor until it is absent. */
  async listDeliveries(msgId, { cursor = "", limit = 50 } = {}) {
    const id = typeof msgId === "string" ? msgId.trim() : "";
    if (!id || id === "." || id === ".." || !Number.isInteger(limit) || limit < 1 || limit > 200) {
      throw new RangeError("A message ID and a limit between 1 and 200 are required");
    }
    const query = new URLSearchParams({ limit: String(limit) });
    if (cursor) query.set("cursor", cursor);
    return this._requestJson(`/api/v1/push/${encodeURIComponent(id)}/deliveries?${query}`, {
      method: "GET",
      headers: { "X-App-Id": this.appId, Authorization: `Bearer ${this.appSecret}` },
    });
  }

  /**
   * Sends a push notification to all devices bound to a user alias.
   */
  async pushToAlias(alias, opts) {
    return this.push(buildShortcutPayload({ aliases: [alias] }, opts));
  }

  /**
   * Sends a push notification to a specific registered device ID.
   */
  async pushToDevice(deviceId, opts) {
    return this.push(buildShortcutPayload({ device_ids: [deviceId] }, opts));
  }

  /**
   * Sends a push notification to all devices matching any of the given tags.
   */
  async pushToTags(tags, opts) {
    const tagList = Array.isArray(tags) ? tags : [tags];
    return this.push(buildShortcutPayload({ tags: tagList }, opts));
  }

  /**
   * Broadcasts a push notification to all devices registered under this app.
   */
  async broadcast(opts) {
    return this.push(buildShortcutPayload({ broadcast: true }, opts));
  }

  /**
   * Sends a push rendered by a server-managed template code and variable map.
   * Omits `priority` unless explicitly specified in `extra`, so the template's
   * server-configured priority takes effect.
   */
  async pushTemplate(templateCode, vars = {}, target, extra = {}) {
    const {
      priority,
      deepLink,
      deep_link,
      eventId,
      event_id,
      eventType,
      event_type,
      ttlSec,
      ttl_sec,
      data,
      ...rest
    } = extra || {};

    const resolvedDeepLink = deep_link ?? deepLink;
    const resolvedEventId = event_id ?? eventId;
    const resolvedEventType = event_type ?? eventType;
    const resolvedTtlSec = ttl_sec ?? ttlSec;

    return this.push({
      ...rest,
      template_code: templateCode,
      vars: vars || {},
      target,
      ...(priority ? { priority } : {}),
      ...(resolvedDeepLink ? { deep_link: resolvedDeepLink } : {}),
      ...(resolvedEventId ? { event_id: resolvedEventId } : {}),
      ...(resolvedEventType ? { event_type: resolvedEventType } : {}),
      ...(resolvedTtlSec && resolvedTtlSec > 0 ? { ttl_sec: resolvedTtlSec } : {}),
      ...(data !== undefined ? { data } : {}),
    });
  }

  /**
   * Checks GET /healthz on the configured MyPush server.
   */
  async health() {
    return this._requestJson("/healthz", { method: "GET" });
  }
}

/**
 * Verifies MyPush custom Webhook HMAC-SHA256 signature headers:
 * X-MyPush-Timestamp + X-MyPush-Signature ("sha256=<hex>").
 *
 * By default enforces a +/-300s replay window (`maxSkewSec = 300`).
 * Pass `maxSkewSec = 0` to disable timestamp freshness validation.
 */
export function verifyWebhookSignature(secret, timestamp, rawBody, signatureHeader, maxSkewSec = 300) {
  if (!secret || timestamp === null || timestamp === undefined || typeof timestamp === "boolean" || !signatureHeader) {
    return false;
  }
  const tsStr = String(timestamp).trim();
  if (!tsStr || tsStr === "0") {
    return false;
  }
  if (maxSkewSec > 0) {
    if (!/^\d+$/.test(tsStr)) {
      return false;
    }
    const tsNum = Number(tsStr);
    if (!Number.isSafeInteger(tsNum) || tsNum <= 0) {
      return false;
    }
    if (Math.abs(Date.now() / 1000 - tsNum) > maxSkewSec) {
      return false;
    }
  }
  const got = String(signatureHeader).trim().replace(/^sha256=/i, "").toLowerCase();
  if (!got) {
    return false;
  }
  const bodyBuf = Buffer.isBuffer(rawBody) ? rawBody : Buffer.from(String(rawBody), "utf8");
  const want = createHmac("sha256", secret)
    .update(`${tsStr}.`)
    .update(bodyBuf)
    .digest("hex");
  const a = Buffer.from(got, "utf8");
  const b = Buffer.from(want, "utf8");
  return a.length === b.length && timingSafeEqual(a, b);
}
