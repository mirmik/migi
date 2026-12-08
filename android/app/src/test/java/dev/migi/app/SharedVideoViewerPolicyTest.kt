package dev.migi.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedVideoViewerPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun recognizesMp4WithVideoOrGenericMime() {
        assertTrue(SharedVideoViewerPolicy.isSupported("clip", "Video/MP4; charset=binary"))
        assertTrue(SharedVideoViewerPolicy.isSupported("clip.MP4", "application/octet-stream"))
        assertTrue(SharedVideoViewerPolicy.isSupported("clip.mp4", "application/mp4"))
        assertFalse(SharedVideoViewerPolicy.isSupported("clip.mp4", "audio/mp4"))
        assertFalse(SharedVideoViewerPolicy.isSupported("clip.webm", "video/webm"))
        assertFalse(SharedVideoViewerPolicy.isSupported("clip.m4a", "application/mp4"))
    }

    @Test
    fun opensOnlyNonEmptyFilesFromTheVideoViewerCache() {
        val directory = folder.newFolder(SharedVideoViewerPolicy.CACHE_DIRECTORY)
        val video = File(directory, "view-clip.mp4").apply { writeBytes(byteArrayOf(1)) }
        val empty = File(directory, "view-empty.mp4").apply { createNewFile() }
        val outside = folder.newFile("view-external.mp4").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(video.canonicalFile, SharedVideoViewerPolicy.resolveViewerFile(folder.root, video.path))
        assertNull(SharedVideoViewerPolicy.resolveViewerFile(folder.root, empty.path))
        assertNull(SharedVideoViewerPolicy.resolveViewerFile(folder.root, outside.path))
    }
}
