package com.probers.debug.ui

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EmbeddedPanelPresentationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rttUsesExactAbsoluteOrWorkspaceRelativeSource() {
        val member = temp.newFolder("member (test)")
        val source = File(member, "src/main.rs").apply { parentFile.mkdirs(); writeText("fn main() {}") }
        assertEquals(source, resolveRttSource(source.absolutePath, "", temp.root))
        assertEquals(source, resolveRttSource("""src\main.rs""", member.path, temp.root))
        assertEquals(source, resolveRttSource("src/main.rs", "", temp.root))
        File(temp.newFolder("second"), "src/main.rs").apply { parentFile.mkdirs(); writeText("") }
        assertNull(resolveRttSource("src/main.rs", "", temp.root))
    }
}
