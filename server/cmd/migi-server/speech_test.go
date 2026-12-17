package main

import (
	"bytes"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"

	"github.com/mirmik/migi/server/internal/events"
	"github.com/quic-go/quic-go/http3"
)

func TestSpeechParts(t *testing.T) {
	input := "# Итог\n\n[Сборка](https://example.com) **не** готова. ~~Лишнее~~\n\n- Один\n- Два\n\n~~~go\npanic()\n~~~\n\n| X | Y |\n|---|---|\n|1|2|\n\n$x^2$\n\n" + strings.Repeat("ж", 501)
	got := speechParts(input)
	want := []string{"Итог", "Сборка не готова.", "Один", "Два", "Код в тексте.", "Таблица в тексте.", "Формула в тексте."}
	if len(got) != len(want)+3 {
		t.Fatalf("%+v", got)
	}
	for i, s := range want {
		if got[i].text != s || got[i].paragraph != i+1 {
			t.Errorf("part %d: %+v", i, got[i])
		}
	}
	var tail string
	for _, p := range got[len(want):] {
		if p.paragraph != 8 || len([]rune(p.text)) > 180 {
			t.Fatal(p)
		}
		tail += p.text
	}
	if tail != strings.Repeat("ж", 501) {
		t.Fatal("lost text")
	}
	if len(speechParts("https://example.com\n\n---")) != 0 {
		t.Fatal("URL read aloud")
	}
}

func TestReportSpeechAccess(t *testing.T) {
	t.Setenv("MIGI_SPEECH_CA", "")
	t.Setenv("MIGI_SPEECH_TOKEN_FILE", "")
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "reader")
	mux := newPublicMux(broker)
	for _, method := range []string{"GET", "POST"} {
		for _, auth := range []bool{false, true} {
			req := httptest.NewRequest(method, "/v1/reports/1/speech", nil)
			want := 401
			if auth {
				req.Header.Set("Authorization", "Bearer "+token)
				want = 501
			}
			w := httptest.NewRecorder()
			mux.ServeHTTP(w, req)
			if w.Code != want {
				t.Fatalf("%s: %d", method, w.Code)
			}
		}
	}
}

func TestSpeechFromFullReport(t *testing.T) {
	broker := newTestBroker(t)
	m, _, err := broker.PublishAgentMessage(t.Context(), events.AgentMessageDraft{
		Agent: "codex", ThreadID: "test", TurnID: "1", Title: "Build", Body: "~~~\n" + strings.Repeat("x", 2300) + "\n~~~\n\nПоследний абзац.",
	})
	if err != nil {
		t.Fatal(err)
	}
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var input struct {
			Text, Voice string
			Stream      bool
		}
		if json.NewDecoder(r.Body).Decode(&input) != nil || input.Text != "Последний абзац." || input.Voice != "test" || !input.Stream || r.Header.Get("Authorization") != "Bearer test" {
			t.Errorf("bad synthesis request: %+v", input)
		}
		w.WriteHeader(503)
	}))
	defer backend.Close()
	s := &reportSpeech{client: backend.Client(), endpoint: backend.URL, token: "test", voice: "test", slot: make(chan struct{}, 1)}
	for _, tc := range []struct {
		method, query string
		code          int
	}{
		{"GET", "", 200}, {"POST", "", 400}, {"POST", "?part=-1", 400}, {"POST", "?part=2", 400}, {"POST", "?part=1", 503},
	} {
		req := httptest.NewRequest(tc.method, "/speech"+tc.query, nil)
		req.SetPathValue("eventID", fmt.Sprint(m.EventID))
		rec := httptest.NewRecorder()
		s.handler(broker).ServeHTTP(rec, req)
		if rec.Code != tc.code || rec.Header().Get("Cache-Control") != "no-store" {
			t.Fatal(rec.Code, rec.Body.String())
		}
		if tc.method == "GET" && strings.TrimSpace(rec.Body.String()) != `{"paragraphs":[1,2]}` {
			t.Fatal(rec.Body.String())
		}
	}
}

// Opt in on Aurora. Exercise device auth, HTTP/3, real synthesis and MP3 decoding
// using only an isolated test archive and a synthetic sentence.
func TestSpeechAurora(t *testing.T) {
	if os.Getenv("MIGI_TEST_SPEECH") != "1" {
		t.Skip("requires local VoxCPM2")
	}
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "reader")
	m, _, err := broker.PublishAgentMessage(t.Context(), events.AgentMessageDraft{Agent: "codex", ThreadID: "test", TurnID: "1", Title: "Build", Body: "Сборка готова. Все проверки прошли успешно. Ответ можно прослушать на телефоне."})
	if err != nil {
		t.Fatal(err)
	}
	address := startHardenedHTTP3Server(t, newPublicMux(broker))
	tr := &http3.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}} // ephemeral HTTP/3 test certificate
	defer tr.Close()
	client := http.Client{Transport: tr, Timeout: 30 * time.Second}
	req, err := http.NewRequest("POST", fmt.Sprintf("https://%s/v1/reports/%d/speech?part=0", address, m.EventID), nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	start := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != "audio/mpeg" {
		t.Fatal(resp.Status)
	}
	var data bytes.Buffer
	if _, err = io.CopyN(&data, resp.Body, 1024); err != nil {
		t.Fatal(err)
	}
	first := time.Since(start)
	if _, err = io.Copy(&data, resp.Body); err != nil {
		t.Fatal(err)
	}
	elapsed := time.Since(start)
	cmd := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "mp3", "-i", "pipe:0", "-f", "s16le", "-ar", "24000", "-ac", "1", "pipe:1")
	cmd.Stdin = &data
	pcm, err := cmd.Output()
	if err != nil || len(pcm) < 48000 || first >= elapsed/2 {
		t.Fatalf("invalid stream: %v, %d bytes, %v/%v", err, len(pcm), first, elapsed)
	}
	t.Logf("first KiB %v, complete %v, decoded %.2f seconds", first, elapsed, float64(len(pcm))/48000)
}
