package dev.aigw.sandbox.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AttachmentsTest {
    @TempDir
    lateinit var tmp: Path

    @Test fun menuOrderAndDedupe() {
        val p = Path.of("/p")
        val a = p.resolve("A.kt")
        val b = p.resolve("B.kt")
        val c = p.resolve("C.kt")
        val menu = attachMenu(current = a, recentlyEdited = listOf(a, b), sessionFiles = listOf(b, c), alreadyAttached = setOf(c))
        assertEquals(listOf(AttachEntry.CurrentFile(a), AttachEntry.Recent(b), AttachEntry.Browse), menu)
    }

    @Test fun menuLimitsRecentFiles() {
        val files = (1..20).map { Path.of("/p/F$it.kt") }
        val menu = attachMenu(null, files, emptyList(), emptySet(), limit = 10)
        assertEquals(11, menu.size)
        assertEquals(AttachEntry.Browse, menu.last())
    }

    @Test fun preparesReferencesCopiesAndImages() {
        val project = Files.createDirectories(tmp.resolve("proj"))
        val clean = Files.writeString(Files.createDirectories(project.resolve("src")).resolve("A.kt"), "class A")
        val dirty = Files.writeString(project.resolve("B.kt"), "class B")
        val outside = Files.writeString(tmp.resolve("notes.txt"), "hello")
        val png = Files.write(tmp.resolve("shot.png"), byteArrayOf(-119, 80, 78, 71))
        val uploaded = mutableListOf<Path>()
        val msg = prepareMessage(
            "Look at these",
            listOf(Attachment(clean), Attachment(dirty, hasLocalChanges = true), Attachment(outside), Attachment(png)),
            project,
        ) { uploaded.add(it); "/tmp/aigw-attachments/k/${uploaded.size}-${it.fileName}" }

        assertEquals(listOf(dirty, outside), uploaded)
        assertEquals(1, msg.images.size)
        assertEquals("image/png", msg.images[0].mediaType)
        assertEquals(listOf("src/A.kt", "B.kt", "notes.txt", "shot.png"), msg.labels)
        assertTrue(msg.text.startsWith("Look at these\n\nAttached files:\n"))
        assertTrue(msg.text.contains("- src/A.kt (project file)"))
        assertTrue(msg.text.contains("- /tmp/aigw-attachments/k/1-B.kt (local version of B.kt, with changes not in the sandbox)"))
        assertTrue(msg.text.contains("- /tmp/aigw-attachments/k/2-notes.txt (copied from the user's machine)"))
    }

    @Test fun onlyImagesNeedNoFileList() {
        val png = Files.write(tmp.resolve("x.PNG"), byteArrayOf(1))
        val msg = prepareMessage("", listOf(Attachment(png)), tmp) { error("no upload") }
        assertEquals("", msg.text)
        assertEquals(1, msg.images.size)
    }

    @Test fun rejectsLargeImages() {
        val big = tmp.resolve("big.jpg")
        Files.write(big, ByteArray((MAX_IMAGE_BYTES + 1).toInt()))
        assertThrows(IllegalArgumentException::class.java) { prepareMessage("", listOf(Attachment(big)), tmp) { "" } }
    }

    @Test fun mediaTypesAndTargets() {
        assertEquals("image/jpeg", imageMediaType("a.JPEG"))
        assertNull(imageMediaType("a.svg"))
        assertEquals("/tmp/aigw-attachments/key/3-my_file__1_.txt", attachmentTarget("key", Path.of("/x/my file (1).txt"), 3))
    }
}
