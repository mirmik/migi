package filepreview

import (
	"bufio"
	"bytes"
	"errors"
	"image"
	"image/jpeg"
	"net"
	"path/filepath"
	"strings"
	"testing"
)

func TestExtendedThumbnailKinds(t *testing.T) {
	for _, tc := range []struct{ name, mime, want string }{
		{"movie.bin", "VIDEO/MP4; codecs=avc1", "Video"},
		{"scene.GLB", "application/octet-stream", "GLB"},
		{"index.htm", "text/plain", "HTML"},
		{"scan.PDF", "", "PDF"},
		{"diagram.svg", "image/svg+xml", "SVG"},
		{"sound.ogg", "", "Audio"},
		{"picture.zip", "image/png", ""},
		{"backup.pptx", "", "ZIP"},
		{"part.stp", "", "STEP"},
		{"note.md", "", "Text"},
		{"unknown.bin", "application/octet-stream", ""},
	} {
		if got := Kind(tc.name, tc.mime); got != tc.want {
			t.Errorf("%s %s: got %q, want %q", tc.name, tc.mime, got, tc.want)
		}
	}
}

func TestExtendedThumbnailSocketAndCache(t *testing.T) {
	root := t.TempDir()
	id := strings.Repeat("a", 32)
	var cache Cache
	get := func(digest string) ([]byte, error) {
		return cache.Extended(t.Context(), root, id, digest, "PDF")
	}
	if _, err := get("missing"); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("helper absent: %v", err)
	}
	server, err := net.Listen("unix", filepath.Join(root, ".thumbnail.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	makeJPEG := func(width int) []byte {
		var b bytes.Buffer
		if err := jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, width, 16)), nil); err != nil {
			t.Fatal(err)
		}
		return b.Bytes()
	}
	good := makeJPEG(Edge)
	responses := [][]byte{[]byte("not an image"), makeJPEG(Edge + 1), append(bytes.Clone(good), make([]byte, MaxBytes)...), good}
	go func() {
		for _, data := range responses {
			conn, err := server.Accept()
			if err != nil {
				return
			}
			line, _ := bufio.NewReader(conn).ReadString('\n')
			if line == id+" PDF\n" {
				_, _ = conn.Write(data)
			}
			conn.Close()
		}
	}()
	for i := 0; i < len(responses)-1; i++ {
		if _, err := get("digest"); !errors.Is(err, ErrUnsupported) {
			t.Fatalf("invalid result %d: %v", i, err)
		}
	}
	for i := 0; i < 2; i++ {
		if body, err := get("digest"); err != nil || !bytes.Equal(body, good) {
			t.Fatalf("valid thumbnail, attempt %d: %v", i, err)
		}
		server.Close()
	}
	if _, err := get("changed"); !errors.Is(err, ErrUnsupported) {
		t.Fatal("changed digest reused cached thumbnail")
	}
}
