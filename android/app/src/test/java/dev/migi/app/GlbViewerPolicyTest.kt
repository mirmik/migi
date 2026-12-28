package dev.migi.app

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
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
        val source = glb("""{"meshes":[{"primitives":[{"attributes":{"POSITION":0,"TEXCOORD_0":2}}]}]}""").array()
        val file = folder.newFile("valid.glb").apply { writeBytes(source) }
        val mapped = GlbViewerPolicy.mapModel(file)
        assertTrue(mapped.isDirect)
        assertTrue(mapped.isReadOnly)
        assertEquals(0, mapped.position())
        assertEquals(file.length().toInt(), mapped.remaining())
        assertArrayEquals(source, ByteArray(mapped.remaining()).also { mapped.get(it) })
    }

    @Test
    fun hidesCustomVertexAttributesOnlyInTheFilamentMapping() {
        val json = """
            {"asset":{"version":"2.0"},"meshes":[
              {"name":"Голова","primitives":[
                {"attributes":{"POSITION":32,"NORMAL":33,"TEXCOORD_0":34,"_THROAT":35,"_OCCLUSION":36},
                 "targets":[{"POSITION":30,"NORMAL":31}],"indices":37,"material":0},
                {"attributes":{"_A":1, "_B":2, "POSITION":3, "_C":4, "NORMAL":5}}]},
              {"primitives":[{"attributes":{"POSITION":0, "_МЕТКА":6, "COLOR_0":1}}]}],
             "extras":{"attributes":{"_THROAT":35}},"buffers":[{"byteLength":4}]}
        """.trimIndent()
        val bin = byteArrayOf(0, -1, 123, 34)
        val source = glb(json, bin).array()
        val file = folder.newFile("portrait.glb").apply { writeBytes(source) }
        val mapped = GlbViewerPolicy.mapModel(file)
        val result = ByteArray(mapped.remaining()).also { mapped.get(it) }
        val binOffset = 20 + mapped.getInt(12)
        val cleaned = String(result, 20, binOffset - 20, Charsets.UTF_8)
        val expected = json.replace(""","_THROAT":35,"_OCCLUSION":36""", "")
            .replace(""""_A":1, "_B":2, """, "")
            .replace(""", "_C":4""", "")
            .replace(""", "_МЕТКА":6""", "")
        assertEquals(expected.filterNot(Char::isWhitespace), cleaned.filterNot(Char::isWhitespace))
        assertArrayEquals(source.copyOfRange(0, 20), result.copyOfRange(0, 20))
        assertArrayEquals(source.copyOfRange(binOffset, source.size), result.copyOfRange(binOffset, result.size))
        assertArrayEquals(source, file.readBytes())
    }

    @Test
    fun checksEmbeddedResourcesEvenAfterFilteringMeshes() {
        val file = folder.newFile("resources.glb")
        val mesh = """"meshes":[{"primitives":[{"attributes":{"_PRIVATE":2,"POSITION":0}}]}]"""
        for (resource in listOf("buffers", "images")) {
            file.writeBytes(glb("""{$mesh,"$resource":[{"uri":"external.bin"}]}""").array())
            assertThrows(IllegalArgumentException::class.java) { GlbViewerPolicy.mapModel(file) }
            file.writeBytes(glb("""{$mesh,"$resource":[{"uri":"data:application/octet-stream;base64,AA=="}]}""").array())
            GlbViewerPolicy.mapModel(file)
        }
    }

    @Test
    fun rejectsMissingStandardAttributesAndInvalidJsonBeforeNativeLoading() {
        val file = folder.newFile("malformed.glb")
        file.writeBytes(glb("""{"meshes":[{"primitives":[{"attributes":{"_EXTRA":1}}]}]}""").array())
        assertThrows(IllegalArgumentException::class.java) { GlbViewerPolicy.mapModel(file) }
        file.writeBytes(glb("""{"meshes":[""", byteArrayOf(0, 0, 0, 0)).array())
        assertThrows(IOException::class.java) { GlbViewerPolicy.mapModel(file) }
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

    private fun glb(json: String = "{}", bin: ByteArray? = null): ByteBuffer {
        val bytes = json.toByteArray()
        val paddedSize = (bytes.size + 3) and -4
        val size = 20 + paddedSize + (bin?.let { 8 + it.size } ?: 0)
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67) // glTF
            putInt(2)
            putInt(capacity())
            putInt(paddedSize)
            putInt(0x4E4F534A) // JSON
            put(bytes)
            repeat(paddedSize - bytes.size) { put(32) }
            if (bin != null) {
                putInt(bin.size)
                putInt(0x004E4942) // BIN
                put(bin)
            }
        }
    }
}
