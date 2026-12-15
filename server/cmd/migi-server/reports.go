package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"time"

	"github.com/mirmik/migi/server/internal/events"
)

const (
	reportPageSize     = 20
	reportPreviewRunes = 240
)

// Keep the device API independent of agent-side thread IDs and working paths.
type deviceReport struct {
	EventID   uint64    `json:"event_id"`
	Agent     string    `json:"agent"`
	Title     string    `json:"title"`
	CreatedAt time.Time `json:"created_at"`
	Body      string    `json:"body"`
	Truncated bool      `json:"truncated,omitempty"`
}

type reportPage struct {
	Reports []deviceReport `json:"reports"`
	More    bool           `json:"more"`
}

func reportForDevice(m events.AgentMessage) deviceReport {
	return deviceReport{EventID: m.EventID, Agent: m.Agent, Title: m.Title, CreatedAt: m.CreatedAt, Body: m.Body}
}

func reportListHandler(broker *events.Broker) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var before uint64
		if query := r.URL.Query(); query.Has("before") {
			var err error
			before, err = strconv.ParseUint(query.Get("before"), 10, 63)
			if err != nil || before == 0 {
				http.Error(w, "invalid report cursor", http.StatusBadRequest)
				return
			}
		}
		messages, err := broker.AgentMessagesBefore(r.Context(), before, reportPageSize+1)
		if err != nil {
			http.Error(w, "cannot read reports", http.StatusInternalServerError)
			return
		}
		page := reportPage{Reports: make([]deviceReport, 0, reportPageSize), More: len(messages) > reportPageSize}
		for _, message := range messages[:min(len(messages), reportPageSize)] {
			report := reportForDevice(message)
			if body := []rune(report.Body); len(body) > reportPreviewRunes {
				report.Body = string(body[:reportPreviewRunes]) + "…"
				report.Truncated = true
			}
			page.Reports = append(page.Reports, report)
		}
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusOK, page)
	}
}

func reportDetailHandler(broker *events.Broker) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, err := strconv.ParseUint(r.PathValue("eventID"), 10, 63)
		if err != nil || id == 0 {
			http.Error(w, "invalid report event ID", http.StatusBadRequest)
			return
		}
		message, err := broker.AgentMessageByEvent(r.Context(), id)
		if errors.Is(err, events.ErrAgentMessageNotFound) {
			http.NotFound(w, r)
			return
		}
		if err != nil {
			http.Error(w, "cannot read report", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Type", "application/json")
		// Avoid expanding a 1 MiB source full of '<', '>' or '&' to 6 MiB.
		encoder := json.NewEncoder(w)
		encoder.SetEscapeHTML(false)
		_ = encoder.Encode(reportForDevice(message))
	}
}
