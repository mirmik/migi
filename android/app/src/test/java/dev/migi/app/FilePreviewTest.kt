package dev.migi.app

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FilePreviewTest {
    private fun preview(name: String, mime: String) = FilePreview.forFile(
        SharedFile("id", name, mime, 1L, "hash", "agent", Instant.EPOCH, Instant.MAX),
    )

    @Test fun resolvesEachViewerWhenBindingMixedFiles() {
        assertEquals(FilePreview.IMAGE, preview("photo.png", "image/png"))
        assertNull(preview("archive.zip", "application/zip"))
        assertEquals(FilePreview.PDF, preview("article.pdf", "application/pdf"))
        assertEquals(FilePreview.AUDIO, preview("song.mp3", "audio/mpeg"))
        assertEquals(FilePreview.VIDEO, preview("clip.mp4", "video/mp4"))
        assertEquals(FilePreview.GLB, preview("model.glb", "model/gltf-binary"))
        assertEquals(FilePreview.HTML, preview("page.htm", "text/html"))
    }

    @Test fun preservesMimeAndExtensionFallbacks() {
        assertEquals(FilePreview.IMAGE, preview("photo.JPG", "application/octet-stream"))
        assertEquals(FilePreview.AUDIO, preview("song.m4a", "application/mp4"))
        assertEquals(FilePreview.PDF, preview("photo.jpg", "application/pdf"))
        assertNull(preview("photo.jpg", "text/plain"))
    }
}
