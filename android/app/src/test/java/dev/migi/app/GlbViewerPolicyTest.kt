package dev.migi.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GlbViewerPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun recognizesBinaryModelsFromMimeOrFilename() {
        assertTrue(GlbViewerPolicy.isSupported("model.bin", "MODEL/GLTF-BINARY; charset=binary"))
        assertTrue(GlbViewerPolicy.isSupported("model.GLB", "application/octet-stream"))
        assertTrue(GlbViewerPolicy.isSupported("model.glb", ""))
        assertFalse(GlbViewerPolicy.isSupported("model.gltf", "model/gltf+json"))
        assertFalse(GlbViewerPolicy.isSupported("model.glb", "image/png"))
        assertFalse(GlbViewerPolicy.isSupported("model.bin", "application/octet-stream"))
    }

    @Test
    fun mapsGlbWithBufferAtStartForFilament() {
        val file = folder.newFile("valid.glb").apply { writeBytes(glb().array()) }
        val mapped = GlbViewerPolicy.mapModel(file)
        assertTrue(mapped.isDirect)
        assertEquals(0, mapped.position())
        assertEquals(file.length().toInt(), mapped.remaining())
    }

    @Test
    fun rejectsWrongVersionAndTruncatedChunks() {
        val file = folder.newFile("invalid.glb")
        val wrongVersion = glb().putInt(4, 1)
        val wrongLength = glb().putInt(8, 28)
        val wrongChunkSize = glb().putInt(12, 8)
        for (invalid in listOf(wrongVersion, wrongLength, wrongChunkSize)) {
            file.writeBytes(invalid.array())
            assertThrows(IllegalArgumentException::class.java) { GlbViewerPolicy.mapModel(file) }
        }
    }

    private fun glb(): ByteBuffer = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(0x46546C67) // glTF
        putInt(2)
        putInt(capacity())
        putInt(4)
        putInt(0x4E4F534A) // JSON
        put("{}  ".toByteArray())
    }
}
