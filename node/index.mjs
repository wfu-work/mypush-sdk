import { createHmac, timingSafeEqual } from "node:crypto";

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

export class MyPushClient {
  /**
   * @param {object} opts
   * @param {string} opts.serverUrl
   * @param {string} opts.appId
   * @param {string} opts.appSecret
   * @param {number} [opts.timeoutMs=10000]
   * @param {number} [opts.maxRetries=2]
   * @param {number} [opts.retryBaseDelayMs=300]
   * @param {typeof fetch} [opts.fetchImpl]
   */
  constructor({
    serverUrl,
    appId,
    appSecret,
    timeoutMs = 10000,
    maxRetries = 2,
    retryBaseDelayMs = 300,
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
    return this._requestJson("/api/v1/push", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-App-Id": this.appId,
        Authorization: `Bearer ${this.appSecret}`,
      },
      body: JSON.stringify(req),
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
  async pushTemplate(templateCode, vars = {}, target = { broadcast: true }, extra = {}) {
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
