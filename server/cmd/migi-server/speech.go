package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"time"

	"github.com/mirmik/migi/server/internal/events"
)

type reportSpeech struct {
	radio                  *radioEditor
	client                 *http.Client
	endpoint, voice, token string
	slot                   chan struct{}
}

// The optional local service is independent of the voice input demo.
// Only a paired device can select a report, never a URL or arbitrary input.
func localReportSpeech() *reportSpeech {
	certFile, tokenFile := os.Getenv("MIGI_SPEECH_CA"), os.Getenv("MIGI_SPEECH_TOKEN_FILE")
	if certFile == "" && tokenFile == "" {
		return nil
	}
	cert, err := os.ReadFile(certFile)
	roots := x509.NewCertPool()
	if err != nil || !roots.AppendCertsFromPEM(cert) {
		slog.Warn("report speech disabled: cannot load MIGI_SPEECH_CA")
		return nil
	}
	token, err := os.ReadFile(tokenFile)
	if err != nil || len(bytes.TrimSpace(token)) == 0 {
		slog.Warn("report speech disabled: cannot load MIGI_SPEECH_TOKEN_FILE")
		return nil
	}
	if _, err := exec.LookPath("ffmpeg"); err != nil {
		slog.Warn("report speech disabled: ffmpeg unavailable")
		return nil
	}
	slog.Info("report speech enabled", "voice", "voxcpm2-aurora-fast5")
	transport := &http.Transport{
		TLSClientConfig:       &tls.Config{RootCAs: roots, ServerName: "llm-proxy"},
		ResponseHeaderTimeout: 8 * time.Second, IdleConnTimeout: 30 * time.Second,
	}
	return &reportSpeech{
		client:   &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }},
		endpoint: "https://127.0.0.1:5058/v1/audio/speech", voice: "voxcpm2-aurora-fast5",
		token: strings.TrimSpace(string(token)), slot: make(chan struct{}, 1),
	}
}

func (s *reportSpeech) handler(broker *events.Broker) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		id, err := strconv.ParseUint(r.PathValue("eventID"), 10, 63)
		if err != nil || id == 0 {
			http.Error(w, "invalid report", 400)
			return
		}
		if s == nil {
			http.Error(w, "speech disabled", 501)
			return
		}
		message, err := broker.AgentMessageByEvent(r.Context(), id)
		if errors.Is(err, events.ErrAgentMessageNotFound) {
			http.NotFound(w, r)
			return
		}
		if err != nil {
			http.Error(w, "cannot read report", 500)
			return
		}
		// Bound Markdown expansion and the size of the phone's media timeline.
		if len(message.Body) > 128<<10 {
			http.Error(w, "report too long for speech", 413)
			return
		}
		var parts []speechPart
		revision := ""
		if r.URL.Query().Has("radio") {
			edition, ok := s.radio.resolve(w, r, id, message.Body)
			if !ok {
				return
			}
			parts, revision = edition.parts, edition.revision
		} else {
			parts = speechParts(message.Body)
		}
		if len(parts) == 0 {
			http.Error(w, "no readable text", 422)
			return
		}
		if len(parts) > 1024 {
			http.Error(w, "too many speech parts", 413)
			return
		}
		if r.Method == http.MethodGet || r.Method == http.MethodHead || r.URL.Query().Get("radio") == "prepare" {
			paragraphs := make([]int, len(parts))
			for i, p := range parts {
				paragraphs[i] = p.paragraph
			}
			plan := map[string]any{"paragraphs": paragraphs}
			if revision != "" {
				plan["radio"] = revision
			}
			writeJSON(w, 200, plan)
			return
		}
		part, err := strconv.ParseUint(r.URL.Query().Get("part"), 10, 31)
		if err != nil || part >= uint64(len(parts)) {
			http.Error(w, "invalid speech part", 400)
			return
		}
		select {
		case s.slot <- struct{}{}:
			defer func() { <-s.slot }()
		default:
			speechBusy(w)
			return
		}
		s.stream(w, r, parts[part].text)
	}
}

func speechBusy(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
	http.Error(w, "speech busy", 503)
}

type speechOutput struct {
	w    http.ResponseWriter
	sent bool
}

func (o *speechOutput) Write(p []byte) (int, error) {
	o.sent = true
	n, err := o.w.Write(p)
	if err == nil {
		err = http.NewResponseController(o.w).Flush()
	}
	return n, err
}

func (s *reportSpeech) stream(w http.ResponseWriter, r *http.Request, part string) {
	ctx, cancel := context.WithTimeout(r.Context(), 75*time.Second)
	defer cancel()
	data, _ := json.Marshal(map[string]any{"voice": s.voice, "text": part, "stream": true})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.endpoint, bytes.NewReader(data))
	if err != nil {
		http.Error(w, "invalid speech configuration", 500)
		return
	}
	req.Header.Set("Authorization", "Bearer "+s.token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := s.client.Do(req)
	if err != nil {
		http.Error(w, "speech unavailable", 502)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode == 503 {
		speechBusy(w)
		return
	}
	if resp.StatusCode != 200 || resp.Header.Get("Content-Type") != "application/octet-stream" ||
		resp.Header.Get("X-Audio-Format") != "f32le" || resp.Header.Get("X-Audio-Channels") != "1" ||
		resp.Header.Get("X-Audio-Sample-Rate") != "48000" {
		http.Error(w, "invalid speech response", 502)
		return
	}
	// Streaming raw input needs no probing. Bound both the process and its input.
	const maxPCM = 48000 * 4 * 60
	pcm := &io.LimitedReader{R: resp.Body, N: maxPCM + 1}
	out := &speechOutput{w: w}
	w.Header().Set("Content-Type", "audio/mpeg")
	cmd := exec.CommandContext(ctx, "ffmpeg", "-nostdin", "-v", "error", "-threads", "1", "-filter_threads", "1",
		"-f", "f32le", "-ar", "48000", "-ac", "1", "-probesize", "32", "-analyzeduration", "1", "-i", "pipe:0",
		"-ar", "24000", "-c:a", "libmp3lame", "-b:a", "48k", "-write_xing", "0", "-id3v2_version", "0",
		"-flush_packets", "1", "-f", "mp3", "pipe:1")
	cmd.Stdin = pcm
	cmd.Stdout = out
	err = cmd.Run()
	if err != nil || !out.sent || pcm.N == 0 || (maxPCM+1-pcm.N)%4 != 0 {
		if out.sent {
			panic(http.ErrAbortHandler)
		}
		http.Error(w, "speech encoding failed", 502)
	}
}
