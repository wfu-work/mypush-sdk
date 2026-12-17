package mypush_test

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/wfu-work/mypush-sdk/go/mypush"
)

func TestClientPushAndHealth(t *testing.T) {
	var gotAppID, gotAuth string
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
			_ = json.NewDecoder(r.Body).Decode(&gotReq)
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

	_, err = cli.PushTemplate(context.Background(), "session_done", map[string]string{"host": "MacAir"}, mypush.Target{Broadcast: true})
	if err != nil {
		t.Fatalf("PushTemplate failed: %v", err)
	}
	if gotReq.TemplateCode != "session_done" || gotReq.Vars["host"] != "MacAir" {
		t.Fatalf("unexpected template request: %+v", gotReq)
	}

	badCli := mypush.NewClient(srv.URL, "app_demo", "wrong_secret")
	_, err = badCli.PushToDevice(context.Background(), "dev_1", "hi", "body", mypush.PriorityNormal, "")
	var apiErr *mypush.APIError
	if !errors.As(err, &apiErr) || apiErr.StatusCode != http.StatusUnauthorized || apiErr.Code != "unauthorized" {
		t.Fatalf("expected unauthorized APIError, got %v", err)
	}
}
