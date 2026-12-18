package mypush

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// BroadcastJob tracks fan-out into inboxes, independently of subsequent device ACKs.
type BroadcastJob struct {
	MsgID         string     `json:"msg_id"`
	EventID       string     `json:"event_id"`
	Status        string     `json:"status"`
	MatchedCount  int        `json:"matched_count"`
	EnqueuedCount int        `json:"enqueued_count"`
	SkippedCount  int        `json:"skipped_count"`
	WebhookCount  int        `json:"webhook_count"`
	Failures      int        `json:"failures"`
	LastError     string     `json:"last_error,omitempty"`
	CreatedAt     time.Time  `json:"created_at"`
	UpdatedAt     time.Time  `json:"updated_at"`
	ExpiresAt     time.Time  `json:"expires_at"`
	NextRetryAt   *time.Time `json:"next_retry_at,omitempty"`
	Deduped       bool       `json:"deduped,omitempty"`
}

// BroadcastAsync accepts a durable broadcast and returns its current progress.
// Use the same event ID when retrying across calls.
func (c *Client) BroadcastAsync(ctx context.Context, title, body string, opts ...PushOption) (*BroadcastJob, error) {
	req := PushRequest{Title: title, Body: body, Priority: PriorityHigh, Target: Target{Broadcast: true}}
	ApplyPushOptions(&req, opts...)
	return c.SubmitBroadcast(ctx, req)
}

// SubmitBroadcast also supports templates. The target must explicitly be broadcast only.
func (c *Client) SubmitBroadcast(ctx context.Context, req PushRequest) (*BroadcastJob, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	t := req.Target
	if !t.Broadcast || len(t.DeviceIDs)+len(t.Aliases)+len(t.Tags) != 0 {
		return nil, errors.New("mypush: async broadcast requires a broadcast-only target")
	}
	req.EventID = eventID(req.EventID)
	raw, err := json.Marshal(req)
	if err != nil {
		return nil, err
	}
	return c.broadcastRequest(ctx, http.MethodPost, "", raw)
}

// GetBroadcast reads the job identified by the receipt's MsgID.
func (c *Client) GetBroadcast(ctx context.Context, msgID string) (*BroadcastJob, error) {
	return c.broadcastRequest(ctx, http.MethodGet, msgID, nil)
}

// RetryBroadcast resumes the unprocessed targets of a failed, unexpired job.
func (c *Client) RetryBroadcast(ctx context.Context, msgID string) (*BroadcastJob, error) {
	return c.broadcastRequest(ctx, http.MethodPost, msgID, nil)
}

func (c *Client) broadcastRequest(ctx context.Context, method, msgID string, body []byte) (*BroadcastJob, error) {
	if err := c.Validate(); err != nil {
		return nil, err
	}
	path := "/api/v1/broadcasts"
	h := c.appHeaders()
	if body != nil {
		h["Content-Type"] = "application/json"
	} else {
		msgID = strings.TrimSpace(msgID)
		if msgID == "" || msgID == "." || msgID == ".." {
			return nil, errors.New("mypush: message ID is required")
		}
		path += "/" + url.PathEscape(msgID)
		if method == http.MethodPost {
			path += "/retry"
		}
	}
	raw, err := c.doRequest(ctx, method, c.serverURL+path, h, body, maxPushResponseBytes)
	if err != nil {
		return nil, err
	}
	var j BroadcastJob
	if err := json.Unmarshal(raw, &j); err != nil {
		return nil, fmt.Errorf("decode broadcast job: %w", err)
	}
	if j.MsgID == "" || j.Status == "" {
		return nil, errors.New("mypush: incomplete broadcast job response")
	}
	return &j, nil
}
