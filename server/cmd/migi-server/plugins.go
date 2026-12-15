package main

import (
	"archive/zip"
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"

	"github.com/mirmik/migi/server/internal/events"
)

const pluginMaxSize = 2 << 20
const pluginRoute = "/v1/plugins/migi"

var pluginVersionPattern = regexp.MustCompile(`^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$`)

type pluginManifest struct {
	Version   string `json:"version"`
	Size      int    `json:"size"`
	SHA256    string `json:"sha256"`
	Signature string `json:"signature"`
}

type pluginRelease struct {
	pluginManifest
	Archive []byte `json:"archive"`
}

// The server serves one immutable snapshot. Local installations retain their
// own previous version. Nothing enters the phone event journal or APK catalog.
type pluginStore struct {
	path   string
	key    ed25519.PublicKey
	mu     sync.RWMutex
	latest *pluginRelease
}

func openPluginStore(root, keyPath string) (*pluginStore, error) {
	raw, err := os.ReadFile(keyPath)
	if err != nil {
		return nil, err
	}
	block, rest := pem.Decode(raw)
	if block == nil || block.Type != "PUBLIC KEY" || len(bytes.TrimSpace(rest)) != 0 {
		return nil, errors.New("expected one PEM public key")
	}
	parsed, err := x509.ParsePKIXPublicKey(block.Bytes)
	key, ok := parsed.(ed25519.PublicKey)
	if err != nil || !ok {
		return nil, errors.New("expected Ed25519 plugin public key")
	}
	dir := filepath.Join(root, "plugins")
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	store := &pluginStore{path: filepath.Join(dir, "migi.json"), key: key}
	f, err := os.Open(store.path)
	if errors.Is(err, os.ErrNotExist) {
		return store, nil
	}
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var saved pluginRelease
	data, err := io.ReadAll(io.LimitReader(f, 3<<20))
	if err != nil || json.Unmarshal(data, &saved) != nil || !store.valid(&saved) {
		return nil, errors.New("saved Migi plugin failed verification")
	}
	store.latest = &saved
	return store, nil
}

func (m pluginManifest) signed() []byte {
	return fmt.Appendf(nil, "migi-codex-plugin-v1\n%s\n%d\n%s\n", m.Version, m.Size, m.SHA256)
}

func (s *pluginStore) valid(r *pluginRelease) bool {
	if !pluginVersionPattern.MatchString(r.Version) || len(r.Archive) == 0 || len(r.Archive) > pluginMaxSize ||
		r.Size != len(r.Archive) || r.SHA256 != fmt.Sprintf("%x", sha256.Sum256(r.Archive)) {
		return false
	}
	signature, err := base64.StdEncoding.Strict().DecodeString(r.Signature)
	if err != nil || !ed25519.Verify(s.key, r.signed(), signature) {
		return false
	}
	zr, err := zip.NewReader(bytes.NewReader(r.Archive), int64(r.Size))
	if err != nil || len(zr.File) > 256 {
		return false
	}
	// Check the signed version against the manifest before promoting the kit.
	file, err := zr.Open("migi/.codex-plugin/plugin.json")
	if err != nil {
		return false
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, 16<<10))
	var manifest struct{ Name, Version string }
	return err == nil && len(raw) < 16<<10 && json.Unmarshal(raw, &manifest) == nil &&
		manifest.Name == "migi" && manifest.Version == r.Version
}

func newerPluginVersion(a, b string) bool {
	aa, bb := strings.Split(a, "."), strings.Split(b, ".")
	for i, part := range aa {
		x, _ := strconv.Atoi(part)
		y, _ := strconv.Atoi(bb[i])
		if x != y {
			return x > y
		}
	}
	return false
}

func (s *pluginStore) routes(mux *http.ServeMux, broker *events.Broker, security *agentSecurity) {
	mux.Handle("POST "+pluginRoute, security.rateLimit("plugin-publish", security.publishRequests,
		authenticatePublisher(broker, http.HandlerFunc(s.publish))))
	mux.Handle("GET "+pluginRoute+"/public-key", security.rateLimit("plugin-read", security.publishRequests,
		authenticateAgent(broker, security, http.HandlerFunc(s.publicKey))))
	read := security.rateLimit("plugin-read", security.publishRequests,
		authenticateAgent(broker, security, http.HandlerFunc(s.read)))
	mux.Handle("GET "+pluginRoute+"/latest", read)
	mux.Handle("GET "+pluginRoute+"/archive/{digest}", read)
}

// Export only the public key actually used by this running store. New machines
// can pin it through the agent TLS connection even before the first release.
func (s *pluginStore) publicKey(w http.ResponseWriter, _ *http.Request) {
	der, err := x509.MarshalPKIXPublicKey(s.key)
	if err != nil {
		http.Error(w, "plugin public key unavailable", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/x-pem-file")
	w.Header().Set("Cache-Control", "no-store")
	w.Write(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
}

func (s *pluginStore) read(w http.ResponseWriter, r *http.Request) {
	s.mu.RLock()
	release := s.latest
	s.mu.RUnlock()
	if release == nil {
		http.NotFound(w, r)
		return
	}
	digest := r.PathValue("digest")
	if digest == "" {
		writeJSON(w, http.StatusOK, release.pluginManifest)
		return
	}
	if digest != release.SHA256 {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "application/zip")
	w.Header().Set("Content-Length", strconv.Itoa(release.Size))
	w.Write(release.Archive)
}

func (s *pluginStore) publish(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("Content-Type") != "application/zip" {
		http.Error(w, "expected application/zip", http.StatusUnsupportedMediaType)
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, pluginMaxSize))
	if err != nil {
		var limit *http.MaxBytesError
		if errors.As(err, &limit) {
			http.Error(w, "plugin too large", http.StatusRequestEntityTooLarge)
		} else {
			http.Error(w, "invalid plugin upload", http.StatusBadRequest)
		}
		return
	}
	candidate := &pluginRelease{pluginManifest: pluginManifest{
		Version: r.Header.Get("X-Migi-Plugin-Version"), Signature: r.Header.Get("X-Migi-Plugin-Signature"),
		SHA256: fmt.Sprintf("%x", sha256.Sum256(body)), Size: len(body),
	}, Archive: body}
	if !s.valid(candidate) {
		http.Error(w, "invalid plugin signature, version or kit", http.StatusUnprocessableEntity)
		return
	}
	status, err := s.promote(candidate)
	if err != nil {
		slog.Error("failed to save plugin", "error", err)
		http.Error(w, "plugin storage failed", http.StatusInternalServerError)
		return
	}
	if status == http.StatusConflict {
		http.Error(w, "version must increase", status)
		return
	}
	publisher := r.Context().Value(publisherContextKey{}).(events.PublisherTokenInfo)
	slog.Info("Migi plugin published", "publisher", publisher.Name, "version", candidate.Version, "sha256", candidate.SHA256)
	writeJSON(w, status, candidate.pluginManifest)
}

func (s *pluginStore) promote(candidate *pluginRelease) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.latest != nil {
		if s.latest.pluginManifest == candidate.pluginManifest {
			return http.StatusOK, nil
		}
		if !newerPluginVersion(candidate.Version, s.latest.Version) {
			return http.StatusConflict, nil
		}
	}
	f, err := os.CreateTemp(filepath.Dir(s.path), ".migi-*.tmp")
	if err != nil {
		return 0, err
	}
	defer os.Remove(f.Name())
	err = json.NewEncoder(f).Encode(candidate)
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return 0, err
	}
	if closeErr != nil {
		return 0, closeErr
	}
	if err = os.Rename(f.Name(), s.path); err != nil {
		return 0, err
	}
	s.latest = candidate
	return http.StatusCreated, nil
}
