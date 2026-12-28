package mypush_test

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	"github.com/wfu-work/mypush-sdk/go/mypush"
)

func signWebhookForTest(secret string, ts int64, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = fmt.Fprintf(mac, "%d.", ts)
	_, _ = mac.Write(body)
	return "sha256=" + hex.EncodeToString(mac.Sum(nil))
}

func TestClientPushAndHealth(t *testing.T) {
	var gotAppID, gotAuth string
	var gotRaw map[string]any
	var gotReq mypush.PushRequest

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/healthz":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"ok":true,"version":"0.1.0","online_sessions":2,"uptime_sec":120}`))
		case "/api/v1/push":
			gotAppID = r.Header.Get("X-App-Id")
			gotAuth = r.Header.Get("Authorization")
			if gotAuth != "Bearer mps_test_secret" {
				w.WriteHeader(http.StatusUnauthorized)
				_, _ = w.Write([]byte(`{"code":"unauthorized","message":"bad secret"}`))
				return
			}
			raw, _ := io.ReadAll(r.Body)
			gotRaw = nil
			_ = json.Unmarshal(raw, &gotRaw)
			gotReq = mypush.PushRequest{}
			_ = json.Unmarshal(raw, &gotReq)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"msg_id":"msg_123","event_id":"evt_1","matched_count":1,"online_sent":1}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	cli := mypush.NewClient(srv.URL, "app_demo", "mps_test_secret")

	h, err := cli.Health(context.Background())
	if err != nil || !h.OK || h.OnlineSessions != 2 {
		t.Fatalf("unexpected health response: %+v err=%v", h, err)
	}

	resp, err := cli.PushToAlias(context.Background(), "admin", "构建完成", "dist 已生成", mypush.PriorityHigh, "mycode://done")
	if err != nil {
		t.Fatalf("PushToAlias failed: %v", err)
	}
	if gotAppID != "app_demo" || resp.MsgID != "msg_123" || resp.OnlineSent != 1 {
		t.Fatalf("unexpected push result: app=%s resp=%+v", gotAppID, resp)
	}
	if len(gotReq.Target.Aliases) != 1 || gotReq.Target.Aliases[0] != "admin" {
		t.Fatalf("expected alias target, got %+v", gotReq.Target)
	}

	// PushTemplate must omit empty "priority" so server template priority takes effect.
	_, err = cli.PushTemplate(context.Background(), "session_done", map[string]string{"host": "MacAir"}, mypush.Target{Broadcast: true})
	if err != nil {
		t.Fatalf("PushTemplate failed: %v", err)
	}
	if gotReq.TemplateCode != "session_done" || gotReq.Vars["host"] != "MacAir" {
		t.Fatalf("unexpected template request: %+v", gotReq)
	}
	if _, hasPriority := gotRaw["priority"]; hasPriority {
		t.Fatalf("expected PushTemplate wire JSON to omit empty priority, got %v", gotRaw)
	}

	// PushToTags & Broadcast helpers with PushOptions.
	_, err = cli.PushToTags(
		context.Background(),
		[]string{"ops", "prod"},
		"磁盘告警",
		"根分区剩余 8%",
		mypush.WithPriority(mypush.PriorityUrgent),
		mypush.WithEventType("alert.disk"),
		mypush.WithEventID("evt_disk_1"),
		mypush.WithTTL(1800),
		mypush.WithData(map[string]string{"host": "db-1"}),
	)
	if err != nil {
		t.Fatalf("PushToTags failed: %v", err)
	}
	if len(gotReq.Target.Tags) != 2 || gotReq.Priority != mypush.PriorityUrgent || gotReq.TTLSec != 1800 || gotReq.Data["host"] != "db-1" {
		t.Fatalf("unexpected PushToTags request: %+v", gotReq)
	}

	_, err = cli.Broadcast(
		context.Background(),
		"系统公告",
		"维护已完成",
		mypush.WithPriority(mypush.PriorityNormal),
		mypush.WithDeepLink("myapp://notice/2"),
	)
	if err != nil {
		t.Fatalf("Broadcast failed: %v", err)
	}
	if !gotReq.Target.Broadcast || gotReq.Priority != mypush.PriorityNormal || gotReq.DeepLink != "myapp://notice/2" {
		t.Fatalf("unexpected Broadcast request: %+v", gotReq)
	}

	badCli := mypush.NewClient(srv.URL, "app_demo", "wrong_secret")
	_, err = badCli.PushToDevice(context.Background(), "dev_1", "hi", "body", mypush.PriorityNormal, "")
	var apiErr *mypush.APIError
	if !errors.As(err, &apiErr) || apiErr.StatusCode != http.StatusUnauthorized || apiErr.Code != "unauthorized" {
		t.Fatalf("expected unauthorized APIError, got %v", err)
	}
}

func TestClientValidate(t *testing.T) {
	cases := []struct {
		name      string
		url       string
		appID     string
		appSecret string
	}{
		{"empty_url", "", "app_1", "mps_1"},
		{"bad_scheme", "ftp://example.com", "app_1", "mps_1"},
		{"empty_app_id", "https://push.example.com", "", "mps_1"},
		{"empty_secret", "https://push.example.com", "app_1", ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cli := mypush.NewClient(tc.url, tc.appID, tc.appSecret)
			if err := cli.Validate(); err == nil {
				t.Fatalf("expected Validate() error for %s", tc.name)
			}
			if _, err := cli.Push(context.Background(), mypush.PushRequest{Title: "t"}); err == nil {
				t.Fatalf("expected Push() validation error for %s", tc.name)
			}
		})
	}
}

func TestVerifyWebhookSignature(t *testing.T) {
	secret := "whsec_go_test"
	body := []byte(`{"msg_id":"msg_99","title":"deploy ok"}`)
	nowTS := time.Now().UTC().Unix()
	validSig := signWebhookForTest(secret, nowTS, body)

	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(nowTS, 10), validSig, body, mypush.DefaultWebhookMaxSkew); err != nil {
		t.Fatalf("expected valid webhook signature, got error: %v", err)
	}

	// Tampered body must fail.
	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(nowTS, 10), validSig, []byte(`{"msg_id":"tampered"}`), mypush.DefaultWebhookMaxSkew); !errors.Is(err, mypush.ErrInvalidWebhookSignature) {
		t.Fatalf("expected ErrInvalidWebhookSignature for tampered body, got: %v", err)
	}

	// Missing sha256= prefix must fail.
	rawHex := validSig[len("sha256="):]
	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(nowTS, 10), rawHex, body, mypush.DefaultWebhookMaxSkew); !errors.Is(err, mypush.ErrInvalidWebhookSignature) {
		t.Fatalf("expected ErrInvalidWebhookSignature without sha256= prefix, got: %v", err)
	}

	// Expired replay timestamp must fail when maxSkew > 0.
	staleTS := nowTS - 600
	staleSig := signWebhookForTest(secret, staleTS, body)
	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(staleTS, 10), staleSig, body, mypush.DefaultWebhookMaxSkew); !errors.Is(err, mypush.ErrExpiredWebhookTimestamp) {
		t.Fatalf("expected ErrExpiredWebhookTimestamp for stale replay, got: %v", err)
	}

	// Far-future timestamp must fail when maxSkew > 0.
	futureTS := nowTS + 600
	futureSig := signWebhookForTest(secret, futureTS, body)
	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(futureTS, 10), futureSig, body, mypush.DefaultWebhookMaxSkew); !errors.Is(err, mypush.ErrExpiredWebhookTimestamp) {
		t.Fatalf("expected ErrExpiredWebhookTimestamp for future timestamp, got: %v", err)
	}

	// maxSkew <= 0 disables timestamp freshness check.
	if err := mypush.VerifyWebhookSignature(secret, strconv.FormatInt(staleTS, 10), staleSig, body, 0); err != nil {
		t.Fatalf("expected maxSkew=0 to skip freshness check, got: %v", err)
	}
}

func TestRetryOn429RetryAfterAnd5xx(t *testing.T) {
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := attempts.Add(1)
		switch n {
		case 1:
			w.Header().Set("Retry-After", "0.02")
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"code":"rate_limited","message":"too many requests"}`))
		case 2:
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte(`{"code":"unavailable","message":"try again"}`))
		default:
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"msg_id":"msg_retry_ok","event_id":"evt_r1","matched_count":1,"online_sent":1}`))
		}
	}))
	defer srv.Close()

	cli := mypush.NewClient(
		srv.URL,
		"app_demo",
		"mps_test_secret",
		mypush.WithMaxRetries(2),
		mypush.WithRetryBaseDelay(10*time.Millisecond),
	)
	start := time.Now()
	resp, err := cli.PushToAlias(context.Background(), "admin", "Retry", "Should succeed", mypush.PriorityHigh, "")
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("expected retry to succeed, got error: %v", err)
	}
	if resp.MsgID != "msg_retry_ok" || attempts.Load() != 3 {
		t.Fatalf("unexpected retry outcome: attempts=%d resp=%+v", attempts.Load(), resp)
	}
	if elapsed < 15*time.Millisecond {
		t.Fatalf("expected Retry-After delay to be respected, elapsed=%v", elapsed)
	}
}

func TestRetryRespectsContextCancel(t *testing.T) {
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts.Add(1)
		w.Header().Set("Retry-After", "30")
		w.WriteHeader(http.StatusTooManyRequests)
		_, _ = w.Write([]byte(`{"code":"rate_limited","message":"slow down"}`))
	}))
	defer srv.Close()

	cli := mypush.NewClient(srv.URL, "app_demo", "mps_test_secret", mypush.WithMaxRetries(3))
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancel()

	_, err := cli.PushToAlias(ctx, "admin", "Cancel", "During Retry-After", mypush.PriorityHigh, "")
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected context.DeadlineExceeded during retry sleep, got: %v", err)
	}
	if attempts.Load() != 1 {
		t.Fatalf("expected cancellation before second attempt, got attempts=%d", attempts.Load())
	}
}

func TestFullDeliveryUnmarshaling(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{
			"msg_id": "msg_full",
			"event_id": "evt_full",
			"matched_count": 1,
			"online_sent": 1,
			"deliveries": [{
				"id": "dlv_100",
				"msg_id": "msg_full",
				"event_id": "evt_full",
				"event_type": "deploy.done",
				"app_id": "app_demo",
				"app_name": "Release Bot",
				"device_id": "dev_7",
				"device_label": "Pixel 9 Pro",
				"route_id": "rt_3",
				"mode": "wss_live",
				"priority": "urgent",
				"title": "发布完成",
				"body": "v1.2.0 已上线",
				"deep_link": "myapp://releases/1.2.0",
				"seq": 55,
				"status": "acked",
				"ack_latency_ms": 38,
				"created_at": "2026-04-01T12:30:00Z",
				"updated_at": "2026-04-01T12:30:01Z"
			}]
		}`))
	}))
	defer srv.Close()

	cli := mypush.NewClient(srv.URL, "app_demo", "mps_test_secret")
	resp, err := cli.Broadcast(context.Background(), "发布完成", "v1.2.0 已上线")
	if err != nil {
		t.Fatalf("Broadcast failed: %v", err)
	}
	if len(resp.Deliveries) != 1 {
		t.Fatalf("expected 1 delivery, got %d", len(resp.Deliveries))
	}
	d := resp.Deliveries[0]
	if d.AppID != "app_demo" || d.AppName != "Release Bot" || d.RouteID != "rt_3" ||
		d.Title != "发布完成" || d.Body != "v1.2.0 已上线" || d.DeepLink != "myapp://releases/1.2.0" ||
		d.AckLatencyMs != 38 || d.CreatedAt.IsZero() || d.UpdatedAt.IsZero() {
		t.Fatalf("full Delivery unmarshaling mismatch: %+v", d)
	}
}

func TestPushSimple(t *testing.T) {
	var gotPath, gotQuery, gotTitle, gotPriority, gotClick, gotEventID, gotAuth, gotBody string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotQuery = r.URL.RawQuery
		gotTitle = r.Header.Get("Title")
		gotPriority = r.Header.Get("Priority")
		gotClick = r.Header.Get("Click")
		gotEventID = r.Header.Get("X-Event-Id")
		gotAuth = r.Header.Get("Authorization")
		b, _ := io.ReadAll(r.Body)
		gotBody = string(b)

		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"msg_id":"msg_simple","event_id":"evt_s1","matched_count":2,"online_sent":2}`))
	}))
	defer srv.Close()

	cli := mypush.NewClient(srv.URL, "app_demo", "mps_test_secret")
	resp, err := cli.PushSimple(
		context.Background(),
		"ci.build",
		"CI 通过",
		"main 分支全部绿灯",
		mypush.WithPriority(mypush.PriorityUrgent),
		mypush.WithDeepLink("https://ci.example.com/123"),
		mypush.WithEventID("evt_s1"),
		mypush.WithAliases("admin", "ops"),
	)
	if err != nil {
		t.Fatalf("PushSimple failed: %v", err)
	}
	if resp.MsgID != "msg_simple" || gotPath != "/push/app_demo/ci.build" || gotQuery != "alias=admin%2Cops" ||
		gotTitle != "CI 通过" || gotPriority != "urgent" || gotClick != "https://ci.example.com/123" ||
		gotEventID != "evt_s1" || gotAuth != "Bearer mps_test_secret" || gotBody != "main 分支全部绿灯" {
		t.Fatalf("PushSimple wire mismatch: path=%s query=%s title=%s pri=%s click=%s evt=%s auth=%s body=%s resp=%+v",
			gotPath, gotQuery, gotTitle, gotPriority, gotClick, gotEventID, gotAuth, gotBody, resp)
	}
}

func TestStableEventIDAcrossTransportRetries(t *testing.T) {
	keys := make(chan string, 6)
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := r.Header.Get("X-Event-Id")
		if r.URL.Path == "/api/v1/push" {
			var req mypush.PushRequest
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
				t.Error(err)
			}
			key = req.EventID
		}
		keys <- key
		if attempts.Add(1)%2 == 1 {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		fmt.Fprint(w, "{}")
	}))
	defer srv.Close()
	c := mypush.NewClient(srv.URL, "app", "secret", mypush.WithRetryBaseDelay(0))
	ctx := context.Background()
	for i := 0; i < 2; i++ {
		if _, err := c.Push(ctx, mypush.PushRequest{Title: "duplicate text", Target: mypush.Target{Broadcast: true}}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.PushSimple(ctx, "event", "title", "body"); err != nil {
		t.Fatal(err)
	}
	if len(keys) != 6 {
		t.Fatalf("expected 6 HTTP requests, got %d", len(keys))
	}
	seen := map[string]bool{}
	for len(keys) > 0 {
		first, retry := <-keys, <-keys
		if first == "" || first != retry || seen[first] {
			t.Fatalf("bad keys %q %q", first, retry)
		}
		seen[first] = true
	}
}

func TestLargeDeliveryResponse(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, `{"matched_count":3000,"deliveries":[`)
		for i := range 3000 {
			if i > 0 {
				fmt.Fprint(w, ",")
			}
			fmt.Fprintf(w, `{"id":"device_%d","body":"%0400d"}`, i, i)
		}
		fmt.Fprint(w, `]}`)
	}))
	defer srv.Close()
	c := mypush.NewClient(srv.URL, "app", "secret")
	resp, err := c.Broadcast(context.Background(), "demo", "body")
	if err != nil || len(resp.Deliveries) != 3000 {
		t.Fatalf("expected 3000 deliveries: %v", err)
	}
}

func TestSummaryAndDeliveryPage(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer secret" || r.Header.Get("X-App-Id") != "app" {
			t.Error("missing credentials")
		}
		switch r.URL.Path {
		case "/api/v1/push/msg_1/deliveries":
			if r.Method != "GET" || r.URL.Query().Get("cursor") != "d+1" || r.URL.Query().Get("limit") != "2" {
				t.Errorf("page %s %s", r.Method, r.URL)
			}
			fmt.Fprint(w, `{"deliveries":[{"id":"d2","status":"acked"}],"next_cursor":"d2"}`)
		case "/api/v1/push", "/push/app/hello":
			if r.Header.Get("X-MyPush-Response") == "summary" {
				fmt.Fprint(w, `{"msg_id":"msg_1","matched_count":4}`)
			} else {
				fmt.Fprint(w, `{"msg_id":"msg_1","deliveries":[{"id":"d1"}]}`)
			}
		default:
			t.Errorf("unexpected URL %s", r.URL)
		}
	}))
	defer srv.Close()
	c := mypush.NewClient(srv.URL, "app", "secret")
	ctx := context.Background()
	resp, err := c.Broadcast(ctx, "t", "b")
	if err != nil || resp.MatchedCount != 4 || len(resp.Deliveries) != 0 {
		t.Fatalf("summary %+v %v", resp, err)
	}
	simple, err := c.PushSimple(ctx, "hello", "t", "b")
	if err != nil || simple.MatchedCount != 4 {
		t.Fatalf("simple %+v %v", simple, err)
	}
	page, err := c.ListDeliveries(ctx, resp.MsgID, "d+1", 2)
	if err != nil || page.NextCursor != "d2" || len(page.Deliveries) != 1 || page.Deliveries[0].Status != "acked" {
		t.Fatalf("page %+v %v", page, err)
	}
	if _, err := c.ListDeliveries(ctx, "msg_1", "", 201); err == nil {
		t.Fatal("oversized page")
	}
	inline, err := mypush.NewClient(srv.URL, "app", "secret", mypush.WithInlineDeliveries(true)).Broadcast(ctx, "t", "b")
	if err != nil || len(inline.Deliveries) != 1 {
		t.Fatalf("inline %+v %v", inline, err)
	}
}

func TestAsyncBroadcastIdentityAndProgress(t *testing.T) {
	var attempts atomic.Int32
	events := make(chan string, 3)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-App-Id") != "a" || r.Header.Get("Authorization") != "Bearer secret" {
			t.Error("wrong credentials")
		}
		switch r.Method + " " + r.URL.Path {
		case "POST /api/v1/broadcasts":
			var req mypush.PushRequest
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil || !req.Target.Broadcast || req.EventID == "" {
				t.Error("bad payload", err)
			}
			events <- req.EventID
			if attempts.Add(1) == 1 {
				w.WriteHeader(503)
				return
			}
			w.WriteHeader(202)
			fmt.Fprintf(w, `{"msg_id":"m","event_id":%q,"status":"queued","matched_count":71}`, req.EventID)
		case "GET /api/v1/broadcasts/m":
			fmt.Fprint(w, `{"msg_id":"m","event_id":"e","status":"retrying","enqueued_count":32,"next_retry_at":"2026-12-01T00:00:00Z"}`)
		case "POST /api/v1/broadcasts/m/retry":
			w.WriteHeader(202)
			fmt.Fprint(w, `{"msg_id":"m","event_id":"e","status":"running","enqueued_count":32}`)
		default:
			t.Error(r.URL)
			w.WriteHeader(404)
		}
	}))
	defer srv.Close()
	c := mypush.NewClient(srv.URL, "a", "secret", mypush.WithRetryBaseDelay(0))
	ctx := t.Context()
	j, err := c.BroadcastAsync(ctx, "title", "body")
	if err != nil || j.MatchedCount != 71 || j.EventID == "" || len(events) != 2 || <-events != j.EventID || <-events != j.EventID {
		t.Fatal(j, err)
	}
	got, err := c.GetBroadcast(ctx, j.MsgID)
	if err != nil || got.Status != "retrying" || got.EnqueuedCount != 32 || got.NextRetryAt == nil {
		t.Fatal(got, err)
	}
	retry, err := c.RetryBroadcast(ctx, j.MsgID)
	if err != nil || retry.Status != "running" {
		t.Fatal(retry, err)
	}
	explicit, err := c.SubmitBroadcast(ctx, mypush.PushRequest{TemplateCode: "demo", EventID: "stable", Target: mypush.Target{Broadcast: true}})
	if err != nil || explicit.EventID != "stable" {
		t.Fatal(explicit, err)
	}
	if _, err := c.GetBroadcast(ctx, ""); err == nil {
		t.Fatal("missing id")
	}
	if _, err := c.SubmitBroadcast(ctx, mypush.PushRequest{Target: mypush.Target{Broadcast: true, Aliases: []string{"qa"}}}); err == nil {
		t.Fatal("mixed target")
	}
}

func TestInvalidTargetNeverReachesNetwork(t *testing.T) {
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Header.Get("X-MyPush-Target") != "explicit" {
			t.Error("missing explicit target header")
		}
		fmt.Fprint(w, `{"msg_id":"m"}`)
	}))
	defer srv.Close()
	c := mypush.NewClient(srv.URL, "app", "secret")
	ctx := context.Background()
	check := func(_ *mypush.PushResponse, err error) {
		t.Helper()
		if err == nil {
			t.Error("invalid target accepted")
		}
	}
	check(c.Push(ctx, mypush.PushRequest{Title: "test"}))
	check(c.PushToAlias(ctx, " ", "t", "b", "", ""))
	check(c.PushToDevice(ctx, "", "t", "b", "", ""))
	check(c.PushToTags(ctx, nil, "t", "b"))
	check(c.PushToTags(ctx, []string{" "}, "t", "b"))
	check(c.PushTemplate(ctx, "t", nil, mypush.Target{Broadcast: true, Tags: []string{"ops"}}))
	check(c.PushSimple(ctx, "event", "t", "b", mypush.WithAliases()))
	check(c.PushSimple(ctx, "event", "t", "b", mypush.WithAliases(" ")))
	check(c.PushSimple(ctx, "event", "t", "b", mypush.WithAliases("admin", " ")))
	if calls.Load() != 0 {
		t.Fatal("invalid requests sent", calls.Load())
	}
	if _, err := c.Broadcast(ctx, "t", "b"); err != nil || calls.Load() != 1 {
		t.Fatal(err)
	}
}
