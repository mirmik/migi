package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPublishChecksInstalledVersion(t *testing.T) {
	for _, test := range []struct {
		name                string
		candidate, observed int64
		response            string
		wantErr             string
	}{
		{"downgrade", 23, 0, `{"highest_installed_version_code":56,"unknown_devices":0}`, "below installed version code 56"},
		{"upgrade", 57, 0, `{"highest_installed_version_code":56,"unknown_devices":0}`, ""},
		{"idempotent retry", 56, 0, `{"highest_installed_version_code":56,"unknown_devices":0}`, ""},
		{"legacy device", 57, 0, `{"highest_installed_version_code":56,"unknown_devices":1}`, "no installed-version report"},
		{"observed legacy version", 57, 56, `{"highest_installed_version_code":0,"unknown_devices":1}`, ""},
		{"observed downgrade", 57, 59, `{"highest_installed_version_code":56,"unknown_devices":1}`, "below installed version code 59"},
	} {
		t.Run(test.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != http.MethodGet || r.URL.Path != "/v1/releases/preflight" ||
					r.Header.Get("Authorization") != "Bearer test-publisher" {
					t.Errorf("unexpected preflight request: %s %s", r.Method, r.URL.Path)
					w.WriteHeader(http.StatusBadRequest)
					return
				}
				fmt.Fprint(w, test.response)
			}))
			defer server.Close()
			err := checkMigiVersion(server.Client(), publisherConfig{
				Endpoint: server.URL + "/v1/releases", Token: "test-publisher",
			}, test.candidate, test.observed)
			if test.wantErr == "" && err != nil || test.wantErr != "" && (err == nil || !strings.Contains(err.Error(), test.wantErr)) {
				t.Fatalf("checkMigiVersion returned %v, want %q", err, test.wantErr)
			}
		})
	}
}

func TestLoadConfig(t *testing.T) {
	path := filepath.Join(t.TempDir(), "publisher.json")
	body := `{
  "endpoint": "https://migi.example:10444/v1/releases",
  "token": "migi_at_id_secret",
  "package_name": "dev.migi.pilot",
  "signer_sha256": "` + strings.Repeat("ab", 32) + `",
  "tls_fingerprint": "` + strings.Repeat("AA:", 31) + `AA"
}`
	if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	config, pin, err := loadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	if config.LegacyPackageName != "dev.migi.pilot" || pin[0] != 0xaa || pin[31] != 0xaa {
		t.Fatalf("unexpected config %#v pin %x", config, pin)
	}
}

func TestLoadConfigAcceptsReusablePublisherCredential(t *testing.T) {
	path := filepath.Join(t.TempDir(), "publisher.json")
	body := `{
  "endpoint": "https://migi.example:10444/v1/releases",
  "token": "migi_at_id_secret",
  "tls_fingerprint": "` + strings.Repeat("aa", 32) + `"
}`
	if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := loadConfig(path); err != nil {
		t.Fatal(err)
	}
}

func TestLoadConfigRejectsCredentialRedirectSurface(t *testing.T) {
	for _, endpoint := range []string{
		"http://migi.example/v1/releases",
		"https://user@migi.example/v1/releases",
		"https://migi.example/v1/releases?next=elsewhere",
		"https://migi.example/not-releases",
	} {
		t.Run(endpoint, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "publisher.json")
			body := `{"endpoint":"` + endpoint +
				`","token":"migi_at_id_secret","package_name":"dev.migi.pilot",` +
				`"signer_sha256":"` + strings.Repeat("ab", 32) +
				`","tls_fingerprint":"` + strings.Repeat("aa", 32) + `"}`
			if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
				t.Fatal(err)
			}
			if _, _, err := loadConfig(path); err == nil {
				t.Fatal("invalid endpoint was accepted")
			}
		})
	}
}
