// Package mypush provides a zero-dependency Go server SDK for sending push notifications
// through a self-hosted MyPush Push Center using AppID + AppSecret credentials.
package mypush

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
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
	ID          string   `json:"id"`
	MsgID       string   `json:"msg_id"`
	EventID     string   `json:"event_id"`
	EventType   string   `json:"event_type"`
	DeviceID    string   `json:"device_id,omitempty"`
	DeviceLabel string   `json:"device_label,omitempty"`
	Mode        string   `json:"mode"`
	Priority    Priority `json:"priority"`
	Status      string   `json:"status"`
	Seq         int64    `json:"seq,omitempty"`
	Error       string   `json:"error,omitempty"`
}

// PushResponse is returned by POST /api/v1/push.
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
	StatusCode int    `json:"-"`
	Code       string `json:"code"`
	Message    string `json:"message"`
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

// WithTimeout configures the default HTTP request timeout.
func WithTimeout(d time.Duration) Option {
	return func(c *Client) {
		if d > 0 {
			c.httpClient.Timeout = d
		}
	}
}

// Client sends server-side push messages to a MyPush Push Center.
type Client struct {
	serverURL  string
	appID      string
	appSecret  string
	httpClient *http.Client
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
	}
	for _, opt := range opts {
		if opt != nil {
			opt(c)
		}
	}
	return c
}

// Push dispatches a structured push request to POST /api/v1/push.
func (c *Client) Push(ctx context.Context, req PushRequest) (*PushResponse, error) {
	body, err := json.Marshal(req)
	if err != nil {
		return nil, fmt.Errorf("marshal push request: %w", err)
	}
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodPost, c.serverURL+"/api/v1/push", bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("X-App-Id", c.appID)
	httpReq.Header.Set("Authorization", "Bearer "+c.appSecret)

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		apiErr := &APIError{StatusCode: resp.StatusCode, Message: strings.TrimSpace(string(raw))}
		_ = json.Unmarshal(raw, apiErr)
		return nil, apiErr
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

// PushTemplate sends a push rendered by a server-managed template code and variables.
func (c *Client) PushTemplate(ctx context.Context, templateCode string, vars map[string]string, target Target) (*PushResponse, error) {
	return c.Push(ctx, PushRequest{
		TemplateCode: templateCode,
		Vars:         vars,
		Target:       target,
	})
}

// Health checks GET /healthz on the configured MyPush server.
func (c *Client) Health(ctx context.Context) (*HealthResponse, error) {
	httpReq, err := http.NewRequestWithContext(ctx, http.MethodGet, c.serverURL+"/healthz", nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 256<<10))
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		return nil, &APIError{StatusCode: resp.StatusCode, Message: strings.TrimSpace(string(raw))}
	}
	var out HealthResponse
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return &out, nil
}
