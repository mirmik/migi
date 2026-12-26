package admin

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestImagePreviewRoutes(t *testing.T) {
	for _, tc := range []struct {
		name, mime, want string
	}{
		{"photo.bin", "IMAGE/JPEG; charset=binary", "image/jpeg"},
		{"photo.PNG", "application/octet-stream", "image/png"},
		{"photo.webp", "", "image/webp"},
		{"animation.gif", "image/gif", "image/gif"},
		{"photo.bmp", "image/x-ms-bmp", "image/bmp"},
		{"photo.avif", "image/avif", "image/avif"},
		{"photo.jpg", "image/jpg", "image/jpeg"},
		{"unsafe.svg", "image/svg+xml", ""},
		{"unsafe.png", "text/html", ""},
		{"unsafe.jpg", "image/svg+xml", ""},
		{"text.txt", "text/plain", ""},
		{"photo.tiff", "image/tiff", ""},
	} {
		t.Run(tc.name+tc.mime, func(t *testing.T) {
			handler, _ := newTestHandler(t)
			file := SharedFile{ID: "test", Name: tc.name, MIME: tc.mime, Size: 5, SHA256: "digest"}
			handler.config.Files = &fakeFileExchange{
				files: []SharedFile{file}, content: map[string][]byte{"test": []byte("image")},
			}
			routes := handler.Routes()
			page := httptest.NewRecorder()
			routes.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/admin/files/", nil))
			if page.Code != http.StatusOK || strings.Contains(page.Body.String(), "image-preview-link") != (tc.want != "") {
				t.Fatalf("preview action for %s: %d %s", tc.mime, page.Code, page.Body.String())
			}
			response := httptest.NewRecorder()
			routes.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/admin/files/test/preview", nil))
			if tc.want == "" {
				if response.Code != http.StatusUnsupportedMediaType {
					t.Fatalf("unsupported preview: %d", response.Code)
				}
			} else if response.Code != http.StatusOK || response.Body.String() != "image" ||
				response.Header().Get("Content-Type") != tc.want ||
				!strings.HasPrefix(response.Header().Get("Content-Disposition"), "inline;") ||
				response.Header().Get("X-Content-Type-Options") != "nosniff" ||
				response.Header().Get("Cache-Control") != "no-store" ||
				response.Header().Get("X-Content-SHA256") != file.SHA256 ||
				!strings.Contains(response.Header().Get("Content-Security-Policy"), "sandbox") {
				t.Fatalf("preview response: %d %v %s", response.Code, response.Header(), response.Body.String())
			}
			download := httptest.NewRecorder()
			routes.ServeHTTP(download, httptest.NewRequest(http.MethodGet, "/admin/files/test/content", nil))
			if download.Code != http.StatusOK || !strings.HasPrefix(download.Header().Get("Content-Disposition"), "attachment;") {
				t.Fatalf("download response: %d %v", download.Code, download.Header())
			}
		})
	}
}

func TestImagePreviewUnavailable(t *testing.T) {
	handler, _ := newTestHandler(t)
	for _, enabled := range []bool{false, true} {
		want := http.StatusServiceUnavailable
		if enabled {
			handler.config.Files = &fakeFileExchange{}
			want = http.StatusNotFound
		}
		response := httptest.NewRecorder()
		handler.Routes().ServeHTTP(response, httptest.NewRequest(http.MethodGet, "/admin/files/missing/preview", nil))
		if response.Code != want {
			t.Fatalf("enabled=%v: status %d, want %d", enabled, response.Code, want)
		}
	}
}

func TestFileThumbnailRoute(t *testing.T) {
	handler, _ := newTestHandler(t)
	var source bytes.Buffer
	if err := png.Encode(&source, image.NewRGBA(image.Rect(0, 0, 1600, 1000))); err != nil {
		t.Fatal(err)
	}
	handler.config.Files = &fakeFileExchange{
		files:   []SharedFile{{ID: "image", MIME: "image/png"}, {ID: "broken", MIME: "image/png"}},
		content: map[string][]byte{"image": source.Bytes(), "broken": []byte("broken")},
	}
	for _, tc := range []struct {
		id   string
		want int
	}{{"image", 200}, {"broken", 415}, {"missing", 404}} {
		response := httptest.NewRecorder()
		handler.Routes().ServeHTTP(response, httptest.NewRequest("GET", "/admin/files/"+tc.id+"/thumbnail", nil))
		if response.Code != tc.want {
			t.Fatalf("%s: %d", tc.id, response.Code)
		}
		if tc.want == 200 {
			config, format, err := image.DecodeConfig(response.Body)
			if err != nil || format != "jpeg" || config.Width != 320 || config.Height != 200 {
				t.Fatalf("thumbnail: %+v %v", config, err)
			}
		}
	}
}

func TestSharedFilePreviews(t *testing.T) {
	for _, tc := range []struct {
		name, mime, kind, want string
	}{
		{"clip.bin", "Video/MP4; codecs=avc1", "MP4", "video/mp4"},
		{"clip.MP4", "application/mp4", "MP4", "video/mp4"},
		{"clip.mp4", "application/octet-stream", "MP4", "video/mp4"},
		{"clip.mp4", "audio/mp4", "", ""},
		{"model.bin", "model/gltf-binary", "GLB", "model/gltf-binary"},
		{"model.GLB", "application/octet-stream", "GLB", "model/gltf-binary"},
		{"model.gltf", "model/gltf+json", "", ""},
		{"report.HTML", "text/html; charset=UTF-8", "HTML", "text/html; charset=utf-8"},
		{"report.htm", "application/octet-stream", "HTML", "text/html; charset=utf-8"},
		{"report.html", "text/plain", "HTML", "text/html; charset=utf-8"},
		{"report.html", "image/svg+xml", "", ""},
	} {
		t.Run(tc.name+tc.mime, func(t *testing.T) {
			handler, _ := newTestHandler(t)
			file := SharedFile{ID: "test", Name: tc.name, MIME: tc.mime, Size: 6}
			handler.config.Files = &fakeFileExchange{
				files: []SharedFile{file}, content: map[string][]byte{"test": []byte("sample")},
			}
			routes := handler.Routes()
			get := func(url string) *httptest.ResponseRecorder {
				response := httptest.NewRecorder()
				routes.ServeHTTP(response, httptest.NewRequest("GET", url, nil))
				return response
			}
			page := get("/admin/files/")
			if strings.Contains(page.Header().Get("Content-Security-Policy"), "'wasm-unsafe-eval'") {
				t.Fatal("WebAssembly should be allowed only inside the HTML preview")
			}
			if strings.Contains(page.Body.String(), "data-preview=") != (tc.kind != "") ||
				(tc.kind != "" && !strings.Contains(page.Body.String(), `data-preview="`+tc.kind+`"`)) {
				t.Fatalf("unexpected preview action: %s", page.Body)
			}
			download := get("/admin/files/test/content")
			if !strings.HasPrefix(download.Header().Get("Content-Disposition"), "attachment;") || download.Body.String() != "sample" {
				t.Fatalf("download: %v", download.Header())
			}
			preview := get("/admin/files/test/preview")
			if tc.want == "" {
				if preview.Code != http.StatusUnsupportedMediaType {
					t.Fatalf("unsupported preview: %d", preview.Code)
				}
				return
			}
			headers := preview.Header()
			csp := headers.Get("Content-Security-Policy")
			if preview.Code != http.StatusOK || headers.Get("Content-Type") != tc.want ||
				!strings.HasPrefix(headers.Get("Content-Disposition"), "inline;") ||
				!strings.Contains(csp, "sandbox") || preview.Body.String() != "sample" {
				t.Fatalf("preview: %d %v %s", preview.Code, headers, preview.Body)
			}
			if strings.Contains(csp, "'wasm-unsafe-eval'") != (tc.kind == "HTML") || strings.Contains(csp, "'unsafe-eval'") {
				t.Fatalf("unexpected script permissions for %s: %s", tc.kind, csp)
			}
			if tc.kind == "HTML" && (strings.Contains(csp, "allow-same-origin") ||
				!strings.Contains(csp, "default-src 'none'") || !strings.Contains(csp, "frame-ancestors 'self'") ||
				headers.Get("X-Frame-Options") != "SAMEORIGIN") {
				t.Fatalf("HTML isolation: %v", headers)
			}
		})
	}
	for _, name := range []string{"large.glb", "large.html"} {
		if sharedFilePreview(SharedFile{Name: name, Size: 101 << 20}).Kind != "" {
			t.Fatalf("oversized preview for %s", name)
		}
	}
}

func TestMP4PreviewRange(t *testing.T) {
	handler, _ := newTestHandler(t)
	handler.config.Files = &fakeFileExchange{
		files:   []SharedFile{{ID: "clip", Name: "clip.mp4", Size: 10}},
		content: map[string][]byte{"clip": []byte("0123456789")},
	}
	req := httptest.NewRequest("GET", "/admin/files/clip/preview", nil)
	req.Header.Set("Range", "bytes=3-5")
	resp := httptest.NewRecorder()
	handler.Routes().ServeHTTP(resp, req)
	if resp.Code != http.StatusPartialContent || resp.Body.String() != "345" ||
		resp.Header().Get("Content-Range") != "bytes 3-5/10" || resp.Header().Get("Content-Length") != "3" {
		t.Fatalf("seek response: %d %v %q", resp.Code, resp.Header(), resp.Body)
	}
}

func browserModelFixture(extra string) []byte {
	// A single triangle with a binary position buffer.
	json := `{"asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0]}],
		"nodes":[{"mesh":0}],"meshes":[{"primitives":[{"attributes":{"POSITION":0}}]}],
		"accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3","min":[-1,-1,0],"max":[1,1,0]}],
		"bufferViews":[{"buffer":0,"byteLength":36}],"buffers":[{"byteLength":36}]` + extra + `}`
	json += strings.Repeat(" ", -len(json)&3)
	var b bytes.Buffer
	binary.Write(&b, binary.LittleEndian, []uint32{0x46546c67, 2, uint32(64 + len(json)), uint32(len(json)), 0x4e4f534a})
	b.WriteString(json)
	binary.Write(&b, binary.LittleEndian, []uint32{36, 0x004e4942})
	binary.Write(&b, binary.LittleEndian, []float32{-1, -1, 0, 1, -1, 0, 0, 1, 0})
	return b.Bytes()
}

func TestBrowserImagePreviewSmoke(t *testing.T) {
	python := os.Getenv("MIGI_BROWSER_PYTHON")
	if python == "" {
		t.Skip("set MIGI_BROWSER_PYTHON for the Chromium image preview test")
	}
	handler, _ := newTestHandler(t)
	var body bytes.Buffer
	picture := image.NewRGBA(image.Rect(0, 0, 1600, 1000))
	picture.Set(0, 0, color.RGBA{R: 255, A: 255})
	if err := png.Encode(&body, picture); err != nil {
		t.Fatal(err)
	}
	videoPath := filepath.Join(t.TempDir(), "sample.mp4")
	// Playwright Chromium ships with VP9 support even on builds without H.264.
	if output, err := exec.CommandContext(t.Context(), "ffmpeg", "-v", "error", "-f", "lavfi", "-i",
		"color=red:size=64x48:rate=5:duration=2", "-c:v", "libvpx-vp9", videoPath).CombinedOutput(); err != nil {
		t.Fatalf("create MP4 fixture: %v %s", err, output)
	}
	video, err := os.ReadFile(videoPath)
	if err != nil {
		t.Fatal(err)
	}
	report := []byte(`<!doctype html><p>Документ</p><button onclick="this.textContent='OK'">Run</button>
		<output></output><script>
		// A valid empty WebAssembly module, embedded like a presentation's decoder.
		WebAssembly.instantiate(Uint8Array.of(0, 97, 115, 109, 1, 0, 0, 0))
			.then(() => document.querySelector('output').textContent = 'Wasm ready');
		</script>`)
	model := browserModelFixture("")
	external := browserModelFixture(`,"images":[{"uri":"/external-texture.png"}]`)
	handler.config.Files = &fakeFileExchange{
		files: []SharedFile{
			{ID: "picture", Name: "Picture <img src=x onerror=alert(1)>.png", MIME: "image/png", Size: int64(body.Len())},
			{ID: "broken", Name: "Broken.png", MIME: "image/png", Size: 6},
			{ID: "report", Name: "Report.html", MIME: "text/html", Size: int64(len(report))},
			{ID: "clip", Name: "Clip.mp4", MIME: "video/mp4", Size: int64(len(video))},
			{ID: "model", Name: "Triangle.glb", MIME: "model/gltf-binary", Size: int64(len(model))},
			{ID: "external", Name: "External.glb", MIME: "model/gltf-binary", Size: int64(len(external))},
			{ID: "text", Name: strings.Repeat("VeryLongFileNameБезПробелов", 12) + ".txt", MIME: "application/x-" + strings.Repeat("long-type", 20), Source: "agent:" + strings.Repeat("long-source", 20), Size: 4},
		},
		content: map[string][]byte{"picture": body.Bytes(), "broken": []byte("broken"), "text": []byte("note"),
			"model": model, "report": report, "clip": video, "external": external},
	}
	// Exercise the relative links behind a reverse proxy path prefix as well.
	server := httptest.NewServer(http.StripPrefix("/migi", handler.Routes()))
	defer server.Close()
	command := exec.CommandContext(t.Context(), python, "../../../scripts/test-files-browser.py", "--url", server.URL+"/migi/admin/files/")
	output, err := command.CombinedOutput()
	t.Log(string(output))
	if err != nil {
		t.Fatal(fmt.Errorf("browser smoke: %w", err))
	}
}
