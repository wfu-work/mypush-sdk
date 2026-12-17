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
  target?: PushTarget;
}

export interface PushDelivery {
  id: string;
  msg_id: string;
  event_id: string;
  event_type: string;
  device_id?: string;
  device_label?: string;
  mode: string;
  priority: PriorityValue;
  status: string;
  seq?: number;
  error?: string;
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
  fetchImpl?: typeof fetch;
}

export interface PushShortcutOptions {
  title: string;
  body: string;
  priority?: PriorityValue;
  deepLink?: string;
  eventId?: string;
  eventType?: string;
  data?: Record<string, string>;
}

export declare class MyPushAPIError extends Error {
  readonly statusCode: number;
  readonly code: string;
  readonly apiMessage: string;
  constructor(statusCode: number, code: string, message: string);
}

export declare class MyPushClient {
  readonly serverUrl: string;
  readonly appId: string;
  constructor(opts: MyPushClientOptions);
  push(req: PushRequest): Promise<PushResponse>;
  pushToAlias(alias: string, opts: PushShortcutOptions): Promise<PushResponse>;
  pushToDevice(deviceId: string, opts: PushShortcutOptions): Promise<PushResponse>;
  pushTemplate(
    templateCode: string,
    vars?: Record<string, string>,
    target?: PushTarget,
    extra?: Partial<PushRequest>
  ): Promise<PushResponse>;
  health(): Promise<HealthResponse>;
}

export declare function verifyWebhookSignature(
  secret: string,
  timestamp: string | number,
  rawBody: string | Buffer,
  signatureHeader: string
): boolean;
