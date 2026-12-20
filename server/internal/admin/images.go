package admin

import (
	"path"
	"strings"
)

// An extension is a fallback for uploads without a specific media type.
func sharedImageMIME(mediaType, ext string) string {
	switch mediaType {
	case "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/avif":
		return mediaType
	case "image/jpg":
		return "image/jpeg"
	case "image/x-ms-bmp":
		return "image/bmp"
	case "", "application/octet-stream":
		switch ext {
		case ".jpg", ".jpeg":
			return "image/jpeg"
		case ".png":
			return "image/png"
		case ".gif":
			return "image/gif"
		case ".webp":
			return "image/webp"
		case ".bmp":
			return "image/bmp"
		case ".avif":
			return "image/avif"
		}
	}
	return ""
}

type filePreview struct {
	Kind string
	MIME string
}

func sharedFilePreview(file SharedFile) filePreview {
	mediaType := strings.ToLower(strings.TrimSpace(strings.SplitN(file.MIME, ";", 2)[0]))
	ext := strings.ToLower(path.Ext(file.Name))
	if mime := sharedImageMIME(mediaType, ext); mime != "" {
		return filePreview{"Image", mime}
	}
	generic := mediaType == "" || mediaType == "application/octet-stream"
	if mediaType == "video/mp4" || (ext == ".mp4" && (generic || mediaType == "application/mp4")) {
		return filePreview{"MP4", "video/mp4"}
	}
	// Match Android's bound for documents and models loaded into memory.
	if file.Size > 100<<20 {
		return filePreview{}
	}
	if mediaType == "model/gltf-binary" || (ext == ".glb" && generic) {
		return filePreview{"GLB", "model/gltf-binary"}
	}
	if (ext == ".html" || ext == ".htm") && (generic || mediaType == "text/html" || mediaType == "text/plain") {
		return filePreview{"HTML", "text/html; charset=utf-8"}
	}
	return filePreview{}
}
