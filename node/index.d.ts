export type PriorityValue = "normal" | "high" | "urgent";

export declare const Priority: Readonly<{
  NORMAL: "normal";
  HIGH: "high";
  URGENT: "urgent";
}>;

export interface PushTarget {
  device_ids?: string[];
  aliases?: string[];
  tags?: string[];
  broadcast?: boolean;
}

export interface PushRequest {
  event_id?: string;
  event_type?: string;
  template_code?: string;
  vars?: Record<string, string>;
  title?: string;
  body?: string;
  priority?: PriorityValue;
  deep_link?: string;
  ttl_sec?: number;
  data?: Record<string, string>;
  target: PushTarget;
}

export interface PushDelivery {
  id: string;
  msg_id: string;
  event_id: string;
  event_type: string;
  app_id?: string;
  app_name?: string;
  device_id?: string;
  device_label?: string;
  route_id?: string;
  mode: string;
  priority: PriorityValue;
  title?: string;
  body?: string;
  deep_link?: string;
  seq?: number;
  status: string;
  ack_latency_ms?: number;
  error?: string;
  created_at?: string;
  updated_at?: string;
}

export interface PushResponse {
  msg_id: string;
  event_id: string;
  deduped?: boolean;
  matched_count: number;
  online_sent: number;
  queued_count: number;
  webhook_count?: number;
  deliveries?: PushDelivery[];
}

export interface BroadcastJob {
  msg_id: string;
  event_id: string;
  status: "queued" | "running" | "retrying" | "completed" | "failed" | "expired";
  matched_count: number;
  enqueued_count: number;
  skipped_count: number;
  webhook_count: number;
  failures: number;
  last_error?: string;
  created_at: string;
  updated_at: string;
  expires_at: string;
  next_retry_at?: string;
  deduped?: boolean;
}

export interface DeliveryPage {
  deliveries: PushDelivery[];
  next_cursor?: string;
}

export interface HealthResponse {
  ok: boolean;
  version: string;
  online_sessions: number;
  uptime_sec: number;
}

export interface MyPushClientOptions {
  serverUrl: string;
  appId: string;
  appSecret: string;
  timeoutMs?: number;
  maxRetries?: number;
  retryBaseDelayMs?: number;
  inlineDeliveries?: boolean;
  fetchImpl?: typeof fetch;
}

export interface PushShortcutOptions {
  title: string;
  body: string;
  priority?: PriorityValue;
  deepLink?: string;
  eventId?: string;
  eventType?: string;
  ttlSec?: number;
  data?: Record<string, string>;
}

export interface PushTemplateExtraOptions extends Partial<PushRequest> {
  deepLink?: string;
  eventId?: string;
  eventType?: string;
  ttlSec?: number;
}

export declare class MyPushAPIError extends Error {
  readonly statusCode: number;
  readonly code: string;
  readonly apiMessage: string;
  readonly retryAfterMs: number | null;
  constructor(statusCode: number, code: string, message: string, retryAfterMs?: number | null);
}

export declare class MyPushClient {
  readonly serverUrl: string;
  readonly appId: string;
  readonly inlineDeliveries: boolean;
  readonly maxRetries: number;
  readonly retryBaseDelayMs: number;
  constructor(opts: MyPushClientOptions);
  push(req: PushRequest): Promise<PushResponse>;
  listDeliveries(msgId: string, options?: { cursor?: string; limit?: number }): Promise<DeliveryPage>;
  pushToAlias(alias: string, opts: PushShortcutOptions): Promise<PushResponse>;
  pushToDevice(deviceId: string, opts: PushShortcutOptions): Promise<PushResponse>;
  pushToTags(tags: string | string[], opts: PushShortcutOptions): Promise<PushResponse>;
  broadcast(opts: PushShortcutOptions): Promise<PushResponse>;
  broadcastAsync(opts: PushShortcutOptions): Promise<BroadcastJob>;
  submitBroadcast(req: PushRequest & { target: { broadcast: true } }): Promise<BroadcastJob>;
  getBroadcast(msgId: string): Promise<BroadcastJob>;
  retryBroadcast(msgId: string): Promise<BroadcastJob>;
  pushTemplate(
    templateCode: string,
    vars: Record<string, string> | undefined,
    target: PushTarget,
    extra?: PushTemplateExtraOptions
  ): Promise<PushResponse>;
  health(): Promise<HealthResponse>;
}

export declare function verifyWebhookSignature(
  secret: string,
  timestamp: string | number,
  rawBody: string | Buffer,
  signatureHeader: string,
  maxSkewSec?: number
): boolean;
