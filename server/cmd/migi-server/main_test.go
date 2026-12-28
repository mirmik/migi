package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/mirmik/migi/server/internal/agentauth"
	"github.com/mirmik/migi/server/internal/events"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

func TestShutdownClosesActiveHTTP3EventStream(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	packetConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer packetConn.Close()
	server := &http3.Server{
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{testCertificate(t)}},
		Handler:   newPublicMux(broker),
	}
	defer server.Close()
	serving := make(chan error, 1)
	go func() { serving <- server.Serve(packetConn) }()
	transport := &http3.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, // Test-only certificate.
	}
	defer transport.Close()
	client := &http.Client{Transport: transport, Timeout: 5 * time.Second}
	request, err := http.NewRequest(http.MethodGet, "https://"+packetConn.LocalAddr().String()+"/v1/events", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+token)
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK || broker.SubscriberCount() != 1 {
		t.Fatalf("active event stream: HTTP %d, subscribers %d", response.StatusCode, broker.SubscriberCount())
	}
	if err := shutdownPublicQUIC(server); err != nil {
		t.Fatalf("graceful shutdown with live event stream: %v", err)
	}
	if _, err := response.Body.Read(make([]byte, 1)); !errors.Is(err, io.EOF) &&
		!errors.Is(err, &http3.Error{Remote: true, ErrorCode: http3.ErrCodeNoError}) {
		t.Fatalf("event stream should end or receive normal QUIC close: %v", err)
	}
	if got := broker.SubscriberCount(); got != 0 {
		t.Fatalf("event subscribers after shutdown = %d", got)
	}
	if err := <-serving; !errors.Is(err, http.ErrServerClosed) {
		t.Fatalf("serve returned %v", err)
	}
}

func TestAdminListenerWaitsOnlyForUnavailableAddress(t *testing.T) {
	var config net.ListenConfig
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	reject := func(context.Context, string, string) (net.Listener, error) {
		return nil, syscall.EADDRNOTAVAIL
	}
	_, err := listenForAdmin(ctx, "192.0.2.1:0", time.Second, reject)
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("missing address should await cancellation: %v", err)
	}
	const address = "127.0.0.1:0"
	attempts := 0
	listener, err := listenForAdmin(t.Context(), address, time.Millisecond, func(ctx context.Context, network, requested string) (net.Listener, error) {
		if network != "tcp" || requested != address {
			t.Fatalf("admin requested an unexpected bind: %s %s", network, requested)
		}
		attempts++
		if attempts < 3 {
			return nil, syscall.EADDRNOTAVAIL
		}
		return config.Listen(ctx, network, requested)
	})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	_, err = listenForAdmin(t.Context(), listener.Addr().String(), time.Second, config.Listen)
	if !errors.Is(err, syscall.EADDRINUSE) {
		t.Fatalf("occupied address should fail immediately: %v", err)
	}
	server := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	})}
	go server.Serve(listener)
	defer server.Close()
	response, err := (&http.Client{Timeout: time.Second}).Get("http://" + listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if attempts != 3 || response.StatusCode != http.StatusNoContent {
		t.Fatalf("after %d bind attempts, received HTTP %d", attempts, response.StatusCode)
	}
}

func TestIngestAcceptsEventsButPublicListenerDoesNot(t *testing.T) {
	broker := newTestBroker(t)
	body := `{"kind":"agent.completed","agent":"builder-1","title":"done"}`

	ingestRequest := httptest.NewRequest(http.MethodPost, "/v1/events", strings.NewReader(body))
	ingestResponse := httptest.NewRecorder()
	newIngestMux(broker).ServeHTTP(ingestResponse, ingestRequest)
	if ingestResponse.Code != http.StatusCreated {
		t.Fatalf("ingest returned %d: %s", ingestResponse.Code, ingestResponse.Body.String())
	}

	publicRequest := httptest.NewRequest(http.MethodPost, "/v1/events", strings.NewReader(body))
	publicResponse := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(publicResponse, publicRequest)
	if publicResponse.Code != http.StatusMethodNotAllowed {
		t.Fatalf("public listener returned %d, want %d", publicResponse.Code, http.StatusMethodNotAllowed)
	}
}

func TestAuthenticatedAgentIngressUsesTokenIdentity(t *testing.T) {
	broker := newTestBroker(t)
	tokenID, plain, tokenHash, err := agentauth.Generate()
	if err != nil {
		t.Fatal(err)
	}
	if err := broker.CreateAgentToken(t.Context(), tokenID, "builder-1", tokenHash[:]); err != nil {
		t.Fatal(err)
	}

	request := httptest.NewRequest(
		http.MethodPost,
		"/v1/agent-events",
		strings.NewReader(`{"kind":"agent.completed","title":"done","body":"build passed"}`),
	)
	request.RemoteAddr = "192.0.2.50:50000"
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Authorization", "Bearer "+plain)
	response := httptest.NewRecorder()
	newAgentMux(broker).ServeHTTP(response, request)
	if response.Code != http.StatusCreated {
		t.Fatalf("agent ingress returned %d: %s", response.Code, response.Body.String())
	}
	var event events.Event
	if err := json.NewDecoder(response.Body).Decode(&event); err != nil {
		t.Fatal(err)
	}
	if event.Agent != "builder-1" || event.Title != "done" {
		t.Fatalf("stored event = %#v", event)
	}

	spoofed := httptest.NewRequest(
		http.MethodPost,
		"/v1/agent-events",
		strings.NewReader(`{"kind":"agent.completed","agent":"admin","title":"spoofed"}`),
	)
	spoofed.RemoteAddr = "192.0.2.50:50001"
	spoofed.Header.Set("Content-Type", "application/json")
	spoofed.Header.Set("Authorization", "Bearer "+plain)
	spoofedResponse := httptest.NewRecorder()
	newAgentMux(broker).ServeHTTP(spoofedResponse, spoofed)
	if spoofedResponse.Code != http.StatusBadRequest {
		t.Fatalf("spoofed agent field returned %d", spoofedResponse.Code)
	}
}

func TestAgentIngressRejectsMissingAndRevokedTokens(t *testing.T) {
	broker := newTestBroker(t)
	tokenID, plain, tokenHash, err := agentauth.Generate()
	if err != nil {
		t.Fatal(err)
	}
	if err := broker.CreateAgentToken(t.Context(), tokenID, "builder-1", tokenHash[:]); err != nil {
		t.Fatal(err)
	}
	handler := newAgentMux(broker)

	request := httptest.NewRequest(http.MethodPost, "/v1/agent-events", strings.NewReader(`{}`))
	request.RemoteAddr = "192.0.2.51:50000"
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusUnauthorized || response.Header().Get("WWW-Authenticate") == "" {
		t.Fatalf("missing token returned %d", response.Code)
	}

	if err := broker.RevokeAgentToken(t.Context(), tokenID); err != nil {
		t.Fatal(err)
	}
	revoked := httptest.NewRequest(http.MethodPost, "/v1/agent-events", strings.NewReader(`{}`))
	revoked.RemoteAddr = "192.0.2.52:50000"
	revoked.Header.Set("Authorization", "Bearer "+plain)
	revokedResponse := httptest.NewRecorder()
	handler.ServeHTTP(revokedResponse, revoked)
	if revokedResponse.Code != http.StatusUnauthorized {
		t.Fatalf("revoked token returned %d", revokedResponse.Code)
	}
}

func TestPublicEventStreamRequiresHTTP3(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	request := httptest.NewRequest(http.MethodGet, "/v1/events", nil)
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(response, request)

	if response.Code != http.StatusHTTPVersionNotSupported {
		t.Fatalf("stream returned %d, want %d", response.Code, http.StatusHTTPVersionNotSupported)
	}
}

func TestAcknowledgementIsPersisted(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	event, err := broker.Publish(t.Context(), events.Input{Kind: "test", Title: "one"})
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(
		http.MethodPost,
		"/v1/ack",
		strings.NewReader(fmt.Sprintf(`{"device_id":"phone-1","through":%d}`, event.ID)),
	)
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(response, request)
	if response.Code != http.StatusNoContent {
		t.Fatalf("ack returned %d: %s", response.Code, response.Body.String())
	}
}

func TestAcknowledgementRejectsFutureCursor(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	request := httptest.NewRequest(
		http.MethodPost,
		"/v1/ack",
		strings.NewReader(`{"device_id":"phone-1","through":1}`),
	)
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(response, request)
	if response.Code != http.StatusBadRequest {
		t.Fatalf("future ack returned %d, want %d: %s", response.Code, http.StatusBadRequest, response.Body.String())
	}
}

func TestPublicEndpointsRequirePairedDevice(t *testing.T) {
	broker := newTestBroker(t)
	for _, request := range []*http.Request{
		httptest.NewRequest(http.MethodGet, "/v1/events", nil),
		httptest.NewRequest(http.MethodPost, "/v1/ack", strings.NewReader(`{"device_id":"phone-1","through":1}`)),
	} {
		response := httptest.NewRecorder()
		newPublicMux(broker).ServeHTTP(response, request)
		if response.Code != http.StatusUnauthorized {
			t.Fatalf("%s returned %d, want 401", request.URL.Path, response.Code)
		}
	}
}

func TestPairingCodeCanBeRedeemedOnlyOnce(t *testing.T) {
	broker := newTestBroker(t)
	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		t.Fatal(err)
	}
	secretHash := sha256.Sum256(secret)
	if err := broker.CreatePairingCode(t.Context(), secretHash[:], time.Now().Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	body := fmt.Sprintf(`{"secret":%q,"device_id":"phone-1","name":"Samsung A54"}`,
		base64.RawURLEncoding.EncodeToString(secret))

	response := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(response, httptest.NewRequest(http.MethodPost, "/v1/pair", strings.NewReader(body)))
	if response.Code != http.StatusCreated {
		t.Fatalf("pair returned %d: %s", response.Code, response.Body.String())
	}
	var paired struct {
		Token string `json:"token"`
	}
	if err := json.NewDecoder(response.Body).Decode(&paired); err != nil || paired.Token == "" {
		t.Fatalf("invalid pair response %q: %v", response.Body.String(), err)
	}

	replay := httptest.NewRecorder()
	newPublicMux(broker).ServeHTTP(replay, httptest.NewRequest(http.MethodPost, "/v1/pair", strings.NewReader(body)))
	if replay.Code != http.StatusUnauthorized {
		t.Fatalf("replayed pair returned %d, want 401", replay.Code)
	}
}

func TestHTTP3StreamsPersistedReplayPages(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	var first events.Event
	var want events.Event
	for index := 0; index < events.ReplayBatchSize+2; index++ {
		var err error
		want, err = broker.Publish(t.Context(), events.Input{
			Kind:  "agent.completed",
			Agent: "builder-1",
			Title: fmt.Sprintf("event-%d", index),
		})
		if err != nil {
			t.Fatal(err)
		}
		if index == 0 {
			first = want
		}
	}
	if err := broker.Acknowledge(t.Context(), "phone-1", first.ID); err != nil {
		t.Fatal(err)
	}

	packetConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := &http3.Server{
		TLSConfig: &tls.Config{
			Certificates: []tls.Certificate{testCertificate(t)},
		},
		Handler:    newPublicMux(broker),
		QUICConfig: newPublicQUICConfig(),
	}
	serveErrors := make(chan error, 1)
	go func() { serveErrors <- server.Serve(packetConn) }()
	t.Cleanup(func() {
		server.Close()
		packetConn.Close()
		select {
		case <-serveErrors:
		case <-time.After(time.Second):
			t.Error("HTTP/3 server did not stop")
		}
	})

	transport := &http3.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, // Test-only certificate.
	}
	t.Cleanup(func() { transport.Close() })
	client := http.Client{Transport: transport, Timeout: 5 * time.Second}
	// A legacy client-supplied cursor must not override the durable server ACK.
	request, err := http.NewRequest(http.MethodGet, "https://"+packetConn.LocalAddr().String()+"/v1/events?after=999999", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+token)
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.ProtoMajor != 3 {
		t.Fatalf("negotiated HTTP/%d, want HTTP/3", response.ProtoMajor)
	}
	decoder := json.NewDecoder(response.Body)
	for id := first.ID + 1; id <= want.ID; id++ {
		var got streamEvent
		if err := decoder.Decode(&got); err != nil {
			t.Fatalf("decode replay event %d: %v", id, err)
		}
		if got.ID != id || !got.Replay || got.Title != fmt.Sprintf("event-%d", id-first.ID) {
			t.Fatalf("streamed event %#v, want replay of %d", got, id)
		}
	}
	live, err := broker.Publish(t.Context(), events.Input{Kind: "test", Title: "live"})
	if err != nil {
		t.Fatal(err)
	}
	var got streamEvent
	if err := decoder.Decode(&got); err != nil {
		t.Fatal(err)
	}
	if got.ID != live.ID || got.Replay {
		t.Fatalf("streamed event %#v, want live event %d", got, live.ID)
	}
}

type replayRecorder struct {
	*httptest.ResponseRecorder
	onFlush func()
}

func (r replayRecorder) Flush() {
	r.ResponseRecorder.Flush()
	r.onFlush()
}

func TestEventPublishedDuringReplayIsLiveOnNextPage(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	for i := 0; i < events.ReplayBatchSize; i++ {
		if _, err := broker.Publish(t.Context(), events.Input{Kind: "test", Title: "history"}); err != nil {
			t.Fatal(err)
		}
	}

	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	req := httptest.NewRequestWithContext(ctx, http.MethodGet, "/v1/events", nil)
	req.ProtoMajor = 3
	req.Header.Set("Authorization", "Bearer "+token)
	recorder := httptest.NewRecorder()
	sent := 0
	w := replayRecorder{recorder, func() {
		if recorder.Body.Len() == 0 {
			return // Initial header flush.
		}
		sent++
		if sent == 1 {
			if _, err := broker.Publish(ctx, events.Input{Kind: "test", Title: "new"}); err != nil {
				t.Fatal(err)
			}
		}
		if sent == events.ReplayBatchSize+1 {
			cancel()
		}
	}}
	newPublicMux(broker).ServeHTTP(w, req)
	decoder := json.NewDecoder(recorder.Body)
	for i := 0; i <= events.ReplayBatchSize; i++ {
		var got streamEvent
		if err := decoder.Decode(&got); err != nil {
			t.Fatal(err)
		}
		if got.Replay != (i < events.ReplayBatchSize) || (i == events.ReplayBatchSize && got.Title != "new") {
			t.Fatalf("unexpected delivery at index %d: %#v", i, got)
		}
	}
}

func TestHardenedHTTP3AllowsAuthenticatedReconnect(t *testing.T) {
	broker := newTestBroker(t)
	token := pairTestDevice(t, broker, "phone-1")
	address := startHardenedHTTP3Server(t, newPublicMux(broker))
	udpAddress, err := net.ResolveUDPAddr("udp4", address)
	if err != nil {
		t.Fatal(err)
	}
	garbageConn, err := net.DialUDP("udp4", nil, udpAddress)
	if err != nil {
		t.Fatal(err)
	}
	garbage := make([]byte, 1200)
	for i := range garbage {
		garbage[i] = byte(i)
	}
	for range 64 {
		if _, err := garbageConn.Write(garbage); err != nil {
			garbageConn.Close()
			t.Fatal(err)
		}
	}
	garbageConn.Close()

	for connection := 1; connection <= 2; connection++ {
		transport := &http3.Transport{
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, // Test-only certificate.
			QUICConfig:      newPublicQUICConfig(),
		}
		client := http.Client{Transport: transport, Timeout: 5 * time.Second}
		request, err := http.NewRequest(
			http.MethodPost,
			"https://"+address+"/v1/ack",
			strings.NewReader(`{"device_id":"phone-1","through":0}`),
		)
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Authorization", "Bearer "+token)
		response, err := client.Do(request)
		if err != nil {
			transport.Close()
			t.Fatalf("connection %d failed: %v", connection, err)
		}
		response.Body.Close()
		transport.Close()
		if response.StatusCode != http.StatusNoContent {
			t.Fatalf("connection %d returned %d", connection, response.StatusCode)
		}
	}
}

func startHardenedHTTP3Server(t *testing.T, handler http.Handler) string {
	t.Helper()
	packetConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	security := newPublicSecurity()
	transport := &quic.Transport{
		Conn:                packetConn,
		VerifySourceAddress: security.verifySourceAddress,
		ConnContext:         security.connectionContext,
		MaxTokenAge:         12 * time.Hour,
	}
	listener, err := transport.ListenEarly(
		http3.ConfigureTLSConfig(&tls.Config{
			Certificates: []tls.Certificate{testCertificate(t)},
			MinVersion:   tls.VersionTLS13,
		}),
		newPublicQUICConfig(),
	)
	if err != nil {
		packetConn.Close()
		t.Fatal(err)
	}
	server := &http3.Server{
		Handler:        handler,
		QUICConfig:     newPublicQUICConfig(),
		IdleTimeout:    2 * time.Minute,
		MaxHeaderBytes: 16 << 10,
	}
	serveErrors := make(chan error, 1)
	go func() { serveErrors <- server.ServeListener(listener) }()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		server.Shutdown(ctx)
		listener.Close()
		transport.Close()
		packetConn.Close()
		select {
		case <-serveErrors:
		case <-time.After(time.Second):
			t.Error("hardened HTTP/3 server did not stop")
		}
	})
	return packetConn.LocalAddr().String()
}

func pairTestDevice(t *testing.T, broker *events.Broker, deviceID string) string {
	t.Helper()
	secretHash := sha256.Sum256([]byte("test pairing secret " + deviceID))
	token := []byte("01234567890123456789012345678901")
	tokenHash := sha256.Sum256(token)
	if err := broker.CreatePairingCode(t.Context(), secretHash[:], time.Now().Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
	if err := broker.RedeemPairingCode(t.Context(), secretHash[:], deviceID, "test device", tokenHash[:]); err != nil {
		t.Fatal(err)
	}
	return base64.RawURLEncoding.EncodeToString(token)
}

func newTestBroker(t *testing.T) *events.Broker {
	t.Helper()
	journal, err := events.OpenSQLite(t.TempDir() + "/events.db")
	if err != nil {
		t.Fatal(err)
	}
	broker := events.NewBroker(journal)
	t.Cleanup(func() { broker.Close() })
	return broker
}

func testCertificate(t *testing.T) tls.Certificate {
	t.Helper()
	publicKey, privateKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "migi test"},
		NotBefore:    time.Now().Add(-time.Minute),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	certificate, err := x509.CreateCertificate(rand.Reader, &template, &template, publicKey, privateKey)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{
		Certificate: [][]byte{certificate},
		PrivateKey:  privateKey,
	}
}
