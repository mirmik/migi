package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/mirmik/migi/server/internal/events"
)

func TestRadioPlan(t *testing.T) {
	b := newTestBroker(t)
	draft := events.AgentMessageDraft{Agent: "codex", ThreadID: "test", TurnID: "1", Title: "Build", Body: "Оригинал.\n\n" + strings.Repeat("x", 2300) + "\n\nНе проверено."}
	m, _, err := b.PublishAgentMessage(t.Context(), draft)
	if err != nil {
		t.Fatal(err)
	}
	var calls atomic.Int32
	model := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		var payload struct {
			Model    string
			Messages []struct{ Role, Content string }
		}
		if err := json.NewDecoder(r.Body).Decode(&payload); err != nil || r.URL.Path != "/v1/chat/completions" || payload.Model != "editor" || len(payload.Messages) != 2 || payload.Messages[1].Role != "user" || payload.Messages[1].Content != draft.Body {
			t.Error("unexpected model request")
		}
		fmt.Fprint(w, `{"choices":[{"finish_reason":"stop","message":{"content":"Готова сборка.\n\nНо проверка ещё впереди."}}]}`)
	}))
	defer model.Close()
	voice := &voiceProcessor{config: voiceConfig{URL: model.URL, Token: "test"}, client: model.Client()}
	editor := &radioEditor{voice: voice, model: "editor"}
	s := &reportSpeech{radio: editor}
	h := s.handler(b)
	request := func(method, q string, want int) string {
		t.Helper()
		req := httptest.NewRequest(method, "/speech"+q, nil)
		req.SetPathValue("eventID", fmt.Sprint(m.EventID))
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != want {
			t.Fatalf("%s %s: %d / %s", method, q, rec.Code, rec.Body.String())
		}
		return rec.Body.String()
	}
	request("GET", "?radio=prepare", 400)
	request("POST", "?radio=prepare&part=0", 400)
	request("POST", "?radio=unknown&part=1", 409)
	editor.generating.Lock()
	request("POST", "?radio=prepare", 503)
	editor.generating.Unlock()
	plan := request("POST", "?radio=prepare", 200)
	edition, ok := editor.find(m.EventID)
	if !ok || len(edition.revision) != 32 || len(edition.parts) != 2 || edition.parts[1].text != "Но проверка ещё впереди." {
		t.Fatal(edition)
	}
	if !strings.Contains(plan, edition.revision) || request("POST", "?radio=prepare", 200) != plan {
		t.Fatal(plan)
	}
	request("POST", "?radio="+edition.revision+"&part=2", 400)
	request("POST", "?radio=wrong&part=0", 409)
	if calls.Load() != 1 || strings.Contains(request("GET", "", 200), "radio") {
		t.Fatal("unexpected regeneration or changed ordinary plan")
	}
	s.radio = nil
	request("POST", "?radio=prepare", 501)
}

func TestRadioRejectsIncompleteScript(t *testing.T) {
	for _, body := range []string{
		`{"choices":[]}`,
		`{"choices":[{"finish_reason":"length","message":{"content":"Обрыв"}}]}`,
		`{"choices":[{"finish_reason":"stop","message":{"content":"<think>private</think>"}}]}`,
		`{"choices":[{"finish_reason":"stop","message":{"content":" "}}]}`,
	} {
		backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, body) }))
		editor := radioEditor{voice: &voiceProcessor{config: voiceConfig{URL: backend.URL}, client: backend.Client()}}
		_, err := editor.adapt(t.Context(), "Пример")
		backend.Close()
		if err == nil {
			t.Fatal("accepted invalid adaptation")
		}
	}
}
