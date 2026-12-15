package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/mirmik/migi/server/internal/events"
)

func TestDeviceReportHistory(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	mux := newPublicMux(broker)
	get := func(path, credential string, want int) string {
		t.Helper()
		r := httptest.NewRequest(http.MethodGet, "/v1/reports"+path, nil)
		if credential != "" {
			r.Header.Set("Authorization", "Bearer "+credential)
		}
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, r)
		if rec.Code != want {
			t.Fatalf("GET %q status %d, want %d: %s", path, rec.Code, want, rec.Body.String())
		}
		if want == 200 && rec.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("missing no-store")
		}
		return rec.Body.String()
	}
	page := func(path string) reportPage {
		t.Helper()
		var result reportPage
		raw := get(path, token, 200)
		if strings.Contains(raw, "private") || strings.Contains(raw, "thread_id") || strings.Contains(raw, "turn_id") {
			t.Fatalf("unexpected report metadata: %s", raw)
		}
		if err := json.Unmarshal([]byte(raw), &result); err != nil {
			t.Fatal(err)
		}
		return result
	}
	get("", "", 401)
	get("/1", "", 401)
	for _, path := range []string{"?before=0", "?before=", "?before=invalid", "/-1", "/0", "/9223372036854775808"} {
		get(path, token, 400)
	}
	if empty := page(""); empty.More || empty.Reports == nil || len(empty.Reports) != 0 {
		t.Fatalf("empty page: %#v", empty)
	}

	// Event IDs include events that are not reports.
	other, err := broker.Publish(t.Context(), events.Input{Kind: "agent.completed", Title: "unrelated"})
	if err != nil {
		t.Fatal(err)
	}
	publish := func(i int, body string) uint64 {
		t.Helper()
		m, _, err := broker.PublishAgentMessage(t.Context(), events.AgentMessageDraft{
			Agent: "codex", ThreadID: "private thread", TurnID: fmt.Sprintf("turn-%d", i),
			CWD: "/private/path", Title: "Codex response: migi", Body: body,
		})
		if err != nil {
			t.Fatal(err)
		}
		return m.EventID
	}
	first := publish(0, "короткий ответ")
	for i := 1; i < reportPageSize; i++ {
		publish(i, "done")
	}
	body := strings.Repeat("ж🌟", 1500) + "\n\n**end**"
	newest := publish(reportPageSize, body)
	list := page("")
	if !list.More || len(list.Reports) != reportPageSize {
		t.Fatalf("first page: %#v", list)
	}
	top := list.Reports[0]
	if top.EventID != newest || !top.Truncated || top.Body != string([]rune(body)[:reportPreviewRunes])+"…" {
		t.Fatalf("wrong preview: %#v", top)
	}
	publish(reportPageSize+1, "new arrival")
	last := page(fmt.Sprintf("?before=%d", list.Reports[len(list.Reports)-1].EventID))
	if last.More || len(last.Reports) != 1 || last.Reports[0].EventID != first ||
		last.Reports[0].Truncated || last.Reports[0].Body != "короткий ответ" {
		t.Fatalf("unstable cursor: %#v", last)
	}
	get(fmt.Sprintf("/%d", other.ID), token, 404)
	var full deviceReport
	raw := get(fmt.Sprintf("/%d", newest), token, 200)
	if err := json.Unmarshal([]byte(raw), &full); err != nil {
		t.Fatal(err)
	}
	if full.EventID != newest || full.Body != body || full.Truncated || strings.Contains(raw, "private") {
		t.Fatal("unexpected report detail")
	}
	if err := broker.RevokeDevice(t.Context(), "phone-1"); err != nil {
		t.Fatal(err)
	}
	get("", token, 401)
	get(fmt.Sprintf("/%d", newest), token, 401)
}
