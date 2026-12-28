// Package mypush provides a zero-dependency Go server SDK for sending push notifications
// through a self-hosted MyPush Push Center using AppID + AppSecret credentials.
package mypush

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Priority controls Android notification channel importance and quiet-hours bypass.
type Priority string

const (
	PriorityNormal Priority = "normal"
	PriorityHigh   Priority = "high"
	PriorityUrgent Priority = "urgent"
)

// DefaultWebhookMaxSkew is the recommended replay-protection window (+/- 5 minutes)
// for VerifyWebhookSignature.
const DefaultWebhookMaxSkew = 5 * time.Minute

var (
	// ErrInvalidWebhookSignature indicates a malformed or mismatched X-MyPush-Signature header.
	ErrInvalidWebhookSignature = errors.New("mypush: invalid webhook signature")
	// ErrExpiredWebhookTimestamp indicates X-MyPush-Timestamp falls outside the allowed skew window.
	ErrExpiredWebhookTimestamp = errors.New("mypush: webhook timestamp outside allowed skew window")
)

// Target selects which devices under the app receive a push message.
type Target struct {
	DeviceIDs []string `json:"device_ids,omitempty"`
	Aliases   []string `json:"aliases,omitempty"`
	Tags      []string `json:"tags,omitempty"`
	Broadcast bool     `json:"broadcast,omitempty"`
}

// PushRequest describes an outbound push notification payload.
type PushRequest struct {
	EventID      string            `json:"event_id,omitempty"`
	EventType    string            `json:"event_type,omitempty"`
	TemplateCode string            `json:"template_code,omitempty"`
	Vars         map[string]string `json:"vars,omitempty"`
	Title        string            `json:"title,omitempty"`
	Body         string            `json:"body,omitempty"`
	Priority     Priority          `json:"priority,omitempty"`
	DeepLink     string            `json:"deep_link,omitempty"`
	TTLSec       int               `json:"ttl_sec,omitempty"`
	Data         map[string]string `json:"data,omitempty"`
	Target       Target            `json:"target,omitempty"`
}

// Delivery summarizes a single device or webhook delivery attempt.
type Delivery struct {
	ID           string    `json:"id"`
	MsgID        string    `json:"msg_id"`
	EventID      string    `json:"event_id"`
	EventType    string    `json:"event_type"`
	AppID        string    `json:"app_id,omitempty"`
	AppName      string    `json:"app_name,omitempty"`
	DeviceID     string    `json:"device_id,omitempty"`
	DeviceLabel  string    `json:"device_label,omitempty"`
	RouteID      string    `json:"route_id,omitempty"`
	Mode         string    `json:"mode"`
	Priority     Priority  `json:"priority"`
	Title        string    `json:"title,omitempty"`
	Body         string    `json:"body,omitempty"`
	DeepLink     string    `json:"deep_link,omitempty"`
	Seq          int64     `json:"seq,omitempty"`
	Status       string    `json:"status"`
	AckLatencyMs int64     `json:"ack_latency_ms,omitempty"`
	Error        string    `json:"error,omitempty"`
	CreatedAt    time.Time `json:"created_at,omitempty"`
	UpdatedAt    time.Time `json:"updated_at,omitempty"`
}

// PushResponse is returned by POST /api/v1/push and POST /push/{appId}/{eventType}.
type PushResponse struct {
	MsgID        string     `json:"msg_id"`
	EventID      string     `json:"event_id"`
	Deduped      bool       `json:"deduped,omitempty"`
	MatchedCount int        `json:"matched_count"`
	OnlineSent   int        `json:"online_sent"`
	QueuedCount  int        `json:"queued_count"`
	WebhookCount int        `json:"webhook_count"`
	Deliveries   []Delivery `json:"deliveries,omitempty"`
}

// HealthResponse is returned by GET /healthz.
type HealthResponse struct {
	OK             bool   `json:"ok"`
	Version        string `json:"version"`
	OnlineSessions int    `json:"online_sessions"`
	UptimeSec      int64  `json:"uptime_sec"`
}

// APIError is returned when the MyPush server responds with a non-2xx status code.
type APIError struct {
	StatusCode int           `json:"-"`
	Code       string        `json:"code"`
	Message    string        `json:"message"`
	RetryAfter time.Duration `json:"-"`
}

func (e *APIError) Error() string {
	if e.Code != "" {
		return fmt.Sprintf("mypush api error (%d %s): %s", e.StatusCode, e.Code, e.Message)
	}
	return fmt.Sprintf("mypush api error (%d): %s", e.StatusCode, e.Message)
}

// Option configures a Client instance.
type Option func(*Client)

// WithHTTPClient sets a custom *http.Client (for proxies, custom TLS, or tests).
func WithHTTPClient(hc *http.Client) Option {
	return func(c *Client) {
		if hc != nil {
			c.httpClient = hc
		}
	}
}

// WithTimeout configures the default HTTP request timeout without mutating caller-owned clients.
func WithTimeout(d time.Duration) Option {
	return func(c *Client) {
		if d > 0 {
			cp := *c.httpClient
			cp.Timeout = d
			c.httpClient = &cp
		}
	}
}

// WithMaxRetries configures automatic retries on HTTP 429, HTTP 5xx, and transient network errors.
// Defaults to 2 retries. Pass 0 to disable retries.
func WithMaxRetries(n int) Option {
	return func(c *Client) {
		if n < 0 {
			n = 0
		}
		c.maxRetries = n
	}
}

// WithRetryBaseDelay configures the initial exponential backoff delay when Retry-After is absent.
// Defaults to 300ms.
func WithRetryBaseDelay(d time.Duration) Option {
	return func(c *Client) {
		if d >= 0 {
			c.retryBaseDelay = d
		}
	}
}

// PushOptions holds optional fields for PushSimple, PushToTags, Broadcast, and PushRequest builders.
type PushOptions struct {
	Priority  Priority
	DeepLink  string
	EventID   string
	EventType string
	TTLSec    int
	Data      map[string]string
	Aliases   []string
}

// PushOption customizes optional fields on shortcut push helpers and PushSimple.
type PushOption func(*PushOptions)

// WithPriority sets the notification priority ("normal", "high", or "urgent").
func WithPriority(p Priority) PushOption {
	return func(o *PushOptions) {
		o.Priority = p
	}
}

// WithDeepLink sets the click-through deep link URI (maps to Click header in PushSimple).
func WithDeepLink(link string) PushOption {
	return func(o *PushOptions) {
		o.DeepLink = link
	}
}

// WithEventID sets the 24-hour idempotency deduplication key (maps to X-Event-Id in PushSimple).
func WithEventID(id string) PushOption {
	return func(o *PushOptions) {
		o.EventID = id
	}
}

// WithEventType sets the logical event category used for routing rule matching.
func WithEventType(eventType string) PushOption {
	return func(o *PushOptions) {
		o.EventType = eventType
	}
}

// WithTTL sets the offline inbox retention TTL in seconds.
func WithTTL(ttlSec int) PushOption {
	return func(o *PushOptions) {
		if ttlSec > 0 {
			o.TTLSec = ttlSec
		}
	}
}

// WithData sets arbitrary string key-value extras delivered to the client SDK.
func WithData(data map[string]string) PushOption {
	return func(o *PushOptions) {
		if len(data) == 0 {
			return
		}
		cp := make(map[string]string, len(data))
		for k, v := range data {
			cp[k] = v
		}
		o.Data = cp
	}
}

// WithAliases targets specific user aliases when calling PushSimple (?alias=a,b).
func WithAliases(aliases ...string) PushOption {
	return func(o *PushOptions) {
		// A non-nil slice records that the caller requested targeting.
		o.Aliases = make([]string, len(aliases))
		for i, a := range aliases {
			o.Aliases[i] = strings.TrimSpace(a)
		}
	}
}

// ApplyPushOptions applies PushOption modifiers onto a PushRequest.
func ApplyPushOptions(req *PushRequest, opts ...PushOption) {
	if req == nil || len(opts) == 0 {
		return
	}
	var po PushOptions
	for _, opt := range opts {
		if opt != nil {
			opt(&po)
		}
	}
	if po.Priority != "" {
		req.Priority = po.Priority
	}
	if po.DeepLink != "" {
		req.DeepLink = po.DeepLink
	}
	if po.EventID != "" {
		req.EventID = po.EventID
	}
	if po.EventType != "" {
		req.EventType = po.EventType
	}
	if po.TTLSec > 0 {
		req.TTLSec = po.TTLSec
	}
	if len(po.Data) > 0 {
		req.Data = po.Data
	}
}

// Client sends server-side push messages to a MyPush Push Center.
type Client struct {
	inlineDeliveries bool
	serverURL        string
	appID            string
	appSecret        string
	httpClient       *http.Client
	maxRetries       int
	retryBaseDelay   time.Duration
}

// WithInlineDeliveries requests v0.2-style per-device details in push responses.
func WithInlineDeliveries(enabled bool) Option {
	return func(c *Client) { c.inlineDeliveries = enabled }
}

// NewClient constructs a MyPush server SDK client authenticated with AppID + AppSecret.
func NewClient(serverURL, appID, appSecret string, opts ...Option) *Client {
	c := &Client{
		serverURL: strings.TrimRight(strings.TrimSpace(serverURL), "/"),
		appID:     strings.TrimSpace(appID),
		appSecret: strings.TrimSpace(appSecret),
		httpClient: &http.Client{
			Timeout: 10 * time.Second,
		},
		maxRetries:     2,
		retryBaseDelay: 300 * time.Millisecond,
	}
	for _, opt := range opts {
		if opt != nil {
			opt(c)
		}
	}
	return c
}

// Validate checks that serverURL, appID, and appSecret are properly configured.
func (c *Client) Validate() error {
	if c == nil {
		return errors.New("mypush: client is nil")
	}
	if c.serverURL == "" {
		return errors.New("mypush: serverURL is required")
	}
	if !strings.HasPrefix(c.serverURL, "http://") && !strings.HasPrefix(c.serverURL, "https://") {
		return errors.New("mypush: serverURL must start with http:// or https://")
	}
	if c.appID == "" {
		return errors.New("mypush: appID is required")
	}
	if c.appSecret == "" {
		return errors.New("mypush: appSecret is required")
	}
	return nil
}

func shouldRetryStatus(statusCode int) bool {
	return statusCode == http.StatusTooManyRequests || (statusCode >= 500 && statusCode <= 599)
}

func parseRetryAfter(raw string) (time.Duration, bool) {
	v := strings.TrimSpace(raw)
	if v == "" {
		return 0, false
	}
	if secs, err := strconv.ParseFloat(v, 64); err == nil && !math.IsNaN(secs) && !math.IsInf(secs, 0) {
		if secs <= 0 {
			return 0, true
		}
		return time.Duration(secs * float64(time.Second)), true
	}
	if t, err := http.ParseTime(v); err == nil {
		d := time.Until(t)
		if d < 0 {
			d = 0
		}
		return d, true
	}
	return 0, false
}

func (c *Client) retryDelay(attempt int, retryAfter time.Duration, hasRetryAfter bool) time.Duration {
	if hasRetryAfter {
		if retryAfter < 0 {
			return 0
		}
		return retryAfter
	}
	if c.retryBaseDelay <= 0 {
		return 0
	}
	return c.retryBaseDelay * time.Duration(1<<attempt)
}

func sleepWithContext(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return ctx.Err()
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func (c *Client) doRequest(
	ctx context.Context,
	method string,
	endpoint string,
	headers map[string]string,
	body []byte,
	maxRespBytes int64,
) ([]byte, error) {
	for attempt := 0; attempt <= c.maxRetries; attempt++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		var bodyReader io.Reader
		if body != nil {
			bodyReader = bytes.NewReader(body)
		}
		httpReq, err := http.NewRequestWithContext(ctx, method, endpoint, bodyReader)
		if err != nil {
			return nil, err
		}
		for k, v := range headers {
			httpReq.Header.Set(k, v)
		}

		resp, err := c.httpClient.Do(httpReq)
		if err != nil {
			if ctx.Err() != nil || attempt >= c.maxRetries {
				return nil, err
			}
			if waitErr := sleepWithContext(ctx, c.retryDelay(attempt, 0, false)); waitErr != nil {
				return nil, waitErr
			}
			continue
		}

		raw, readErr := io.ReadAll(io.LimitReader(resp.Body, maxRespBytes+1))
		_ = resp.Body.Close()
		if readErr != nil {
			if ctx.Err() != nil || attempt >= c.maxRetries {
				return nil, readErr
			}
			if waitErr := sleepWithContext(ctx, c.retryDelay(attempt, 0, false)); waitErr != nil {
				return nil, waitErr
			}
			continue
		}

		if resp.StatusCode >= 200 && resp.StatusCode < 300 {
			if int64(len(raw)) > maxRespBytes {
				return nil, fmt.Errorf("mypush: server returned HTTP %d but response exceeded %d bytes", resp.StatusCode, maxRespBytes)
			}
			return raw, nil
		}

		retryAfter, hasRetryAfter := parseRetryAfter(resp.Header.Get("Retry-After"))
		apiErr := &APIError{
			StatusCode: resp.StatusCode,
			Message:    strings.TrimSpace(string(raw)),
			RetryAfter: retryAfter,
		}
		_ = json.Unmarshal(raw, apiErr)

		if shouldRetryStatus(resp.StatusCode) && attempt < c.maxRetries {
			if waitErr := sleepWithContext(ctx, c.retryDelay(attempt, retryAfter, hasRetryAfter)); waitErr != nil {
				return nil, waitErr
			}
			continue
		}
		return nil, apiErr
	}
	return nil, errors.New("mypush: request failed after retries")
}

// Allocate the event ID before serializing the request. Every transport retry
// must carry the same key, but two independent calls must remain independent.
func eventID(id string) string {
	if id = strings.TrimSpace(id); id != "" {
		return id
	}
	var b [16]byte
	rand.Read(b[:])
	return "evt_" + hex.EncodeToString(b[:])
}

// Legacy servers can include every delivery in the response. Keep a bounded read and
// distinguish oversized successful responses from failed sends.
const maxPushResponseBytes = 16 << 20

func (c *Client) appHeaders() map[string]string {
	return map[string]string{"X-App-Id": c.appID, "Authorization": "Bearer " + c.appSecret}
}

func (c *Client) pushHeaders(contentType string) map[string]string {
	h := c.appHeaders()
	h["Content-Type"] = contentType
	if !c.inlineDeliveries {
		h["X-MyPush-Response"] = "summary"
	}
	return h
}

// DeliveryPage contains device deliveries and an empty NextCursor on the last page.
type DeliveryPage struct {
	Deliveries []Delivery `json:"deliveries"`
	NextCursor string     `json:"next_cursor,omitempty"`
}

// ListDeliveries returns one page for an accepted message. Pass "" and 0 for the first 50.
func (c *Client) ListDeliveries(ctx context.Context, msgID, cursor string, limit int) (*DeliveryPage, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	msgID = strings.TrimSpace(msgID)
	if msgID == "" || msgID == "." || msgID == ".." || limit < 0 || limit > 200 {
		return nil, errors.New("mypush: message ID and a limit between 0 and 200 are required")
	}
	if limit == 0 {
		limit = 50
	}
	q := url.Values{"limit": {strconv.Itoa(limit)}}
	if cursor != "" {
		q.Set("cursor", cursor)
	}
	endpoint := c.serverURL + "/api/v1/push/" + url.PathEscape(msgID) + "/deliveries?" + q.Encode()
	raw, err := c.doRequest(ctx, http.MethodGet, endpoint, c.appHeaders(), nil, maxPushResponseBytes)
	if err != nil {
		return nil, err
	}
	var page DeliveryPage
	if err := json.Unmarshal(raw, &page); err != nil {
		return nil, fmt.Errorf("decode deliveries: %w", err)
	}
	return &page, nil
}

// validate requires an explicit audience even when talking to a legacy server.
func (t Target) validate() error {
	hasSelectors := len(t.DeviceIDs)+len(t.Aliases)+len(t.Tags) > 0
	if hasSelectors == t.Broadcast {
		return errors.New("mypush: provide a non-empty target or only broadcast=true")
	}
	for _, values := range [][]string{t.DeviceIDs, t.Aliases, t.Tags} {
		for _, v := range values {
			if strings.TrimSpace(v) == "" {
				return errors.New("mypush: blank target selector")
			}
		}
	}
	return nil
}

// Push dispatches a structured push request to POST /api/v1/push.
func (c *Client) Push(ctx context.Context, req PushRequest) (*PushResponse, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	if err := req.Target.validate(); err != nil {
		return nil, err
	}
	req.EventID = eventID(req.EventID)
	body, err := json.Marshal(req)
	if err != nil {
		return nil, fmt.Errorf("marshal push request: %w", err)
	}
	headers := c.pushHeaders("application/json")
	headers["X-MyPush-Target"] = "explicit"
	raw, err := c.doRequest(ctx, http.MethodPost, c.serverURL+"/api/v1/push", headers, body, maxPushResponseBytes)
	if err != nil {
		return nil, err
	}
	var out PushResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, fmt.Errorf("decode push response: %w", err)
	}
	return &out, nil
}

// PushToAlias sends a push notification targeted to all devices bound to alias.
func (c *Client) PushToAlias(ctx context.Context, alias, title, body string, priority Priority, deepLink string) (*PushResponse, error) {
	return c.Push(ctx, PushRequest{
		Title:    title,
		Body:     body,
		Priority: priority,
		DeepLink: deepLink,
		Target:   Target{Aliases: []string{alias}},
	})
}

// PushToDevice sends a push notification targeted to a specific registered device ID.
func (c *Client) PushToDevice(ctx context.Context, deviceID, title, body string, priority Priority, deepLink string) (*PushResponse, error) {
	return c.Push(ctx, PushRequest{
		Title:    title,
		Body:     body,
		Priority: priority,
		DeepLink: deepLink,
		Target:   Target{DeviceIDs: []string{deviceID}},
	})
}

// PushToTags sends a push notification targeted to all devices matching any of the given tags.
func (c *Client) PushToTags(ctx context.Context, tags []string, title, body string, opts ...PushOption) (*PushResponse, error) {
	req := PushRequest{
		Title:    title,
		Body:     body,
		Priority: PriorityHigh,
		Target:   Target{Tags: append([]string(nil), tags...)},
	}
	ApplyPushOptions(&req, opts...)
	return c.Push(ctx, req)
}

// Broadcast sends a push notification to all registered devices under the configured app.
func (c *Client) Broadcast(ctx context.Context, title, body string, opts ...PushOption) (*PushResponse, error) {
	req := PushRequest{
		Title:    title,
		Body:     body,
		Priority: PriorityHigh,
		Target:   Target{Broadcast: true},
	}
	ApplyPushOptions(&req, opts...)
	return c.Push(ctx, req)
}

// PushTemplate sends a push rendered by a server-managed template code and variables.
// Priority is omitted so the server template's configured priority takes effect unless overridden.
func (c *Client) PushTemplate(ctx context.Context, templateCode string, vars map[string]string, target Target) (*PushResponse, error) {
	return c.Push(ctx, PushRequest{
		TemplateCode: templateCode,
		Vars:         vars,
		Target:       target,
	})
}

// PushSimple sends a lightweight one-liner push via POST /push/{appId}/{eventType}
// using plain-text body and Title / Priority / Click / X-Event-Id headers.
// By default broadcasts to all app devices; pass WithAliases(...) to target specific aliases.
func (c *Client) PushSimple(ctx context.Context, eventType, title, body string, opts ...PushOption) (*PushResponse, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	evType := strings.TrimSpace(eventType)
	if evType == "" {
		return nil, errors.New("mypush: eventType is required for PushSimple")
	}
	var po PushOptions
	for _, opt := range opts {
		if opt != nil {
			opt(&po)
		}
	}
	endpoint := fmt.Sprintf("%s/push/%s/%s", c.serverURL, url.PathEscape(c.appID), url.PathEscape(evType))
	if po.Aliases != nil {
		if len(po.Aliases) == 0 {
			return nil, errors.New("mypush: WithAliases requires a non-empty alias")
		}
		for _, alias := range po.Aliases {
			if strings.Contains(alias, ",") || strings.TrimSpace(alias) == "" {
				return nil, errors.New("mypush: pass each non-empty alias separately")
			}
		}
		q := url.Values{}
		q.Set("alias", strings.Join(po.Aliases, ","))
		endpoint += "?" + q.Encode()
	}
	headers := c.pushHeaders("text/plain; charset=utf-8")
	if t := strings.TrimSpace(title); t != "" {
		headers["Title"] = t
	}
	if po.Priority != "" {
		headers["Priority"] = string(po.Priority)
	}
	if po.DeepLink != "" {
		headers["Click"] = po.DeepLink
	}
	headers["X-Event-Id"] = eventID(po.EventID)

	raw, err := c.doRequest(ctx, http.MethodPost, endpoint, headers, []byte(body), maxPushResponseBytes)
	if err != nil {
		return nil, err
	}
	var out PushResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, fmt.Errorf("decode push response: %w", err)
	}
	return &out, nil
}

// Health checks GET /healthz on the configured MyPush server.
func (c *Client) Health(ctx context.Context) (*HealthResponse, error) {
	if c == nil || c.serverURL == "" {
		return nil, errors.New("mypush: serverURL is required")
	}
	if !strings.HasPrefix(c.serverURL, "http://") && !strings.HasPrefix(c.serverURL, "https://") {
		return nil, errors.New("mypush: serverURL must start with http:// or https://")
	}
	raw, err := c.doRequest(ctx, http.MethodGet, c.serverURL+"/healthz", nil, nil, 256<<10)
	if err != nil {
		return nil, err
	}
	var out HealthResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// VerifyWebhookSignature validates MyPush custom webhook HMAC-SHA256 headers:
// X-MyPush-Timestamp (unix seconds) and X-MyPush-Signature ("sha256=<hex>").
//
// If maxSkew > 0, timestamps older or newer than maxSkew relative to time.Now()
// are rejected with ErrExpiredWebhookTimestamp to prevent replay attacks
// (use DefaultWebhookMaxSkew = 5*time.Minute in production).
// Pass maxSkew <= 0 to disable timestamp freshness validation (e.g. deterministic tests).
func VerifyWebhookSignature(secret, timestamp, signature string, rawBody []byte, maxSkew time.Duration) error {
	if secret == "" {
		return fmt.Errorf("%w: webhook secret is empty", ErrInvalidWebhookSignature)
	}
	tsStr := strings.TrimSpace(timestamp)
	if tsStr == "" {
		return fmt.Errorf("%w: webhook timestamp is empty", ErrInvalidWebhookSignature)
	}
	ts, err := strconv.ParseInt(tsStr, 10, 64)
	if err != nil || ts <= 0 {
		return fmt.Errorf("%w: invalid webhook timestamp %q", ErrInvalidWebhookSignature, timestamp)
	}
	if maxSkew > 0 {
		skew := time.Since(time.Unix(ts, 0))
		if skew < 0 {
			skew = -skew
		}
		if skew > maxSkew {
			return fmt.Errorf("%w: skew %s exceeds max %s", ErrExpiredWebhookTimestamp, skew.Round(time.Second), maxSkew)
		}
	}

	sig := strings.TrimSpace(signature)
	if len(sig) < len("sha256=") || !strings.EqualFold(sig[:len("sha256=")], "sha256=") {
		return fmt.Errorf("%w: signature must start with sha256=", ErrInvalidWebhookSignature)
	}
	gotDigest, err := hex.DecodeString(strings.ToLower(sig[len("sha256="):]))
	if err != nil || len(gotDigest) != sha256.Size {
		return fmt.Errorf("%w: malformed hex digest", ErrInvalidWebhookSignature)
	}

	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = mac.Write([]byte(tsStr))
	_, _ = mac.Write([]byte("."))
	_, _ = mac.Write(rawBody)
	expected := mac.Sum(nil)

	if !hmac.Equal(gotDigest, expected) {
		return fmt.Errorf("%w: digest mismatch", ErrInvalidWebhookSignature)
	}
	return nil
}
