package filepreview

import (
	"bytes"
	"context"
	"image/jpeg"
	"io"
	"net"
	"path"
	"path/filepath"
	"strings"
	"time"
)

// Kind selects an optional rasterizer. This does not grant permission to serve
// the source inline. In particular SVG and PDF remain download-only originals.
func Kind(name, mime string) string {
	switch strings.ToLower(strings.TrimSpace(strings.SplitN(mime, ";", 2)[0])) {
	case "image/jpeg", "image/jpg", "image/png", "image/gif", "image/bmp", "image/x-ms-bmp", "image/webp":
		return ""
	case "image/avif", "image/tiff":
		return "Raster"
	case "video/mp4", "video/webm", "video/quicktime", "video/x-matroska", "video/x-msvideo":
		return "Video"
	case "audio/mpeg", "audio/mp4", "audio/ogg", "audio/flac", "audio/wav", "audio/webm":
		return "Audio"
	case "model/gltf-binary":
		return "GLB"
	case "application/pdf":
		return "PDF"
	case "image/svg+xml":
		return "SVG"
	case "text/html":
		return "HTML"
	}
	switch strings.ToLower(path.Ext(name)) {
	case ".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v":
		return "Video"
	case ".ogg", ".oga", ".mp3", ".flac", ".m4a", ".aac", ".opus", ".wav":
		return "Audio"
	case ".html", ".htm":
		return "HTML"
	case ".glb":
		return "GLB"
	case ".pdf":
		return "PDF"
	case ".svg":
		return "SVG"
	case ".step", ".stp":
		return "STEP"
	case ".igs", ".iges":
		return "IGES"
	case ".stl":
		return "STL"
	case ".rar", ".7z", ".tar", ".gz", ".xz", ".bz2":
		return "Archive"
	case ".blend":
		return "Blend"
	case ".avif", ".tif", ".tiff", ".ico", ".exr", ".psd", ".tga":
		return "Raster"
	case ".zip", ".docx", ".pptx", ".xlsx", ".odt", ".ods", ".odp", ".epub":
		return "ZIP"
	case ".md", ".txt", ".rst", ".csv", ".log", ".json", ".yaml", ".yml", ".toml", ".xml",
		".go", ".c", ".h", ".cpp", ".py", ".js", ".css", ".kt", ".rs", ".sh", ".ts":
		return "Text"
	}
	return ""
}

// Request a single JPEG from the socket-activated helper. The transfer store
// validates the ID and expiry first. Neither paths nor file contents are sent.
func (c *Cache) Extended(ctx context.Context, root, id, digest, kind string) ([]byte, error) {
	return c.cached(ctx, id+":"+digest, func() ([]byte, error) {
		ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
		defer cancel()
		conn, err := (&net.Dialer{}).DialContext(ctx, "unix", filepath.Join(root, ".thumbnail.sock"))
		if err != nil {
			return nil, ErrUnsupported
		}
		defer conn.Close()
		stop := context.AfterFunc(ctx, func() { conn.Close() })
		defer stop()
		if _, err := io.WriteString(conn, id+" "+kind+"\n"); err != nil {
			return nil, ErrUnsupported
		}
		body, err := io.ReadAll(io.LimitReader(conn, MaxBytes+1))
		if err != nil || len(body) > MaxBytes {
			return nil, ErrUnsupported
		}
		cfg, err := jpeg.DecodeConfig(bytes.NewReader(body))
		if err != nil || cfg.Width < 1 || cfg.Height < 1 || cfg.Width > Edge || cfg.Height > Edge {
			return nil, ErrUnsupported
		}
		return body, nil
	})
}
