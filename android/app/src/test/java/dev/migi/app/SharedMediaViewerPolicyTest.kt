package dev.migi.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedMediaViewerPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun recognizesMp4WithVideoOrGenericMime() {
        assertTrue(SharedMediaViewerPolicy.isVideo("clip", "Video/MP4; charset=binary"))
        assertTrue(SharedMediaViewerPolicy.isVideo("clip.MP4", "application/octet-stream"))
        assertTrue(SharedMediaViewerPolicy.isVideo("clip.mp4", "application/mp4"))
        assertFalse(SharedMediaViewerPolicy.isVideo("clip.mp4", "audio/mp4"))
        assertFalse(SharedMediaViewerPolicy.isVideo("clip.webm", "video/webm"))
        assertFalse(SharedMediaViewerPolicy.isVideo("clip.m4a", "application/mp4"))
    }

    @Test
    fun recognizesAudioWithoutOverridingExplicitNonAudioTypes() {
        assertTrue(SharedMediaViewerPolicy.isAudio("voice", "Audio/MPEG; charset=binary"))
        assertTrue(SharedMediaViewerPolicy.isAudio("voice.M4A", "application/mp4"))
        assertTrue(SharedMediaViewerPolicy.isAudio("voice.opus", "application/ogg"))
        assertTrue(SharedMediaViewerPolicy.isAudio("voice.FLAC", "application/octet-stream"))
        assertFalse(SharedMediaViewerPolicy.isAudio("voice.mp3", "text/html"))
        assertFalse(SharedMediaViewerPolicy.isAudio("clip.mp4", "application/mp4"))
        assertFalse(SharedMediaViewerPolicy.isAudio("playlist.m3u", "audio/x-mpegurl"))
    }

    @Test
    fun opensOnlyNonEmptyFilesFromTheMediaViewerCache() {
        val directory = folder.newFolder(SharedMediaViewerPolicy.CACHE_DIRECTORY)
        val video = File(directory, "view-clip.mp4").apply { writeBytes(byteArrayOf(1)) }
        val audio = File(directory, "view-recording.audio").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(audio.canonicalFile, SharedMediaViewerPolicy.resolveViewerFile(folder.root, audio.path))
        val empty = File(directory, "view-empty.mp4").apply { createNewFile() }
        val outside = folder.newFile("view-external.mp4").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(video.canonicalFile, SharedMediaViewerPolicy.resolveViewerFile(folder.root, video.path))
        assertNull(SharedMediaViewerPolicy.resolveViewerFile(folder.root, empty.path))
        assertNull(SharedMediaViewerPolicy.resolveViewerFile(folder.root, outside.path))
    }
}
