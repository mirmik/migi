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
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"github.com/mirmik/migi/server/internal/agentauth"
)

func TestPluginChannel(t *testing.T) {
	pub, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	root := t.TempDir()
	pin := filepath.Join(root, "test.pub")
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(pin, pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}), 0600); err != nil {
		t.Fatal(err)
	}
	broker := newTestBroker(t)
	aid, agent, ahash, err := agentauth.Generate()
	if err != nil {
		t.Fatal(err)
	}
	if err = broker.CreateAgentToken(t.Context(), aid, "reader", ahash[:]); err != nil {
		t.Fatal(err)
	}
	pid, publisher, phash, err := agentauth.Generate()
	if err != nil {
		t.Fatal(err)
	}
	if err = broker.CreatePublisherToken(t.Context(), pid, "publisher", phash[:]); err != nil {
		t.Fatal(err)
	}
	var mux http.Handler
	restart := func() {
		s, err := openPluginStore(root, pin)
		if err != nil {
			t.Fatal(err)
		}
		mux = newAgentMuxWithAllStores(broker, nil, nil, nil, newAgentSecurity(), nil, s)
	}
	restart()
	kit := func(version, extra string) []byte {
		var b bytes.Buffer
		z := zip.NewWriter(&b)
		f, err := z.Create("migi/.codex-plugin/plugin.json")
		if err != nil {
			t.Fatal(err)
		}
		fmt.Fprintf(f, `{"name":"migi","version":%q,"extra":%q}`, version, extra)
		if err = z.Close(); err != nil {
			t.Fatal(err)
		}
		return b.Bytes()
	}
	request := func(token, route, version string, body []byte, expect int) []byte {
		t.Helper()
		method := "GET"
		if body != nil {
			method = "POST"
		}
		req := httptest.NewRequest(method, pluginRoute+route, bytes.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		if body != nil {
			m := pluginManifest{Version: version, Size: len(body), SHA256: fmt.Sprintf("%x", sha256.Sum256(body))}
			sig := ed25519.Sign(priv, m.signed())
			if version == "0.0.4" {
				sig[0] ^= 1
			}
			req.Header.Set("Content-Type", "application/zip")
			req.Header.Set("X-Migi-Plugin-Version", version)
			req.Header.Set("X-Migi-Plugin-Signature", base64.StdEncoding.EncodeToString(sig))
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != expect {
			t.Fatalf("%s %s: got %d, want %d", method, route, w.Code, expect)
		}
		return w.Body.Bytes()
	}
	v := kit("0.1.9", "")
	request("", "/public-key", "", nil, 401)
	request(publisher, "/public-key", "", nil, 401)
	wantKey := pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der})
	if !bytes.Equal(request(agent, "/public-key", "", nil, 200), wantKey) {
		t.Fatal("wrong plugin key before first publication")
	}
	request("", "/latest", "", nil, 401)
	request(publisher, "/latest", "", nil, 401)
	request(agent, "/latest", "", nil, 404)
	request(agent, "", "0.1.9", v, 401)
	request(publisher, "", "0.0.4", kit("0.0.4", ""), 422)
	request(publisher, "", "0.1.8", v, 422)
	request(publisher, "", "0.1.9", bytes.Repeat([]byte{1}, pluginMaxSize+1), 413)
	request(publisher, "", "0.1.9", v, 201)
	request(publisher, "", "0.1.9", v, 200)
	request(publisher, "", "0.1.9", kit("0.1.9", "replacement"), 409)
	request(publisher, "", "0.1.7", kit("0.1.7", ""), 409)
	restart()
	if !bytes.Equal(request(agent, "/public-key", "", nil, 200), wantKey) {
		t.Fatal("wrong plugin key after restart")
	}
	var m pluginManifest
	if err = json.Unmarshal(request(agent, "/latest", "", nil, 200), &m); err != nil || m.Version != "0.1.9" {
		t.Fatal(m, err)
	}
	path := "/archive/" + m.SHA256
	request("", path, "", nil, 401)
	if !bytes.Equal(request(agent, path, "", nil, 200), v) {
		t.Fatal("wrong plugin kit")
	}
	request(publisher, "", "0.1.10", kit("0.1.10", ""), 201)
	request(agent, path, "", nil, 404)
	if err = broker.RevokeAgentToken(t.Context(), aid); err != nil {
		t.Fatal(err)
	}
	request(agent, "/latest", "", nil, 401)
	request(agent, "/public-key", "", nil, 401)
	if err = os.WriteFile(filepath.Join(root, "plugins/migi.json"), []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err = openPluginStore(root, pin); err == nil {
		t.Fatal("corrupt stored artifact accepted")
	}
}
