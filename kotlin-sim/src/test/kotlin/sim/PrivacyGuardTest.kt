package sim

import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Public-repo privacy guard: tracked sources, tests and docs must not contain user-specific
 * filesystem paths or fragments that pin fixtures to a real person's dated health records.
 */
class PrivacyGuardTest {

    private val repoRoot: File = File(System.getProperty("user.dir")).let {
        if (File(it, "build.gradle.kts").isFile && it.name == "kotlin-sim") it.parentFile else it
    }

    private val forbidden = listOf(
        Regex("""/home/[a-z][a-z0-9_-]*/"""),
        Regex("""\bmymuse\b"""),
        Regex("""\bkrypto\b""", RegexOption.IGNORE_CASE),
        Regex("""BCR #\d+"""),
        Regex("""\b(Dec|Nov) \d{1,2}\b"""),
        Regex("""2026-12-(0[5-9]|1\d)"""),
        Regex("""Wed AM Run"""),
        Regex("""diabetes nurse""", RegexOption.IGNORE_CASE),
        Regex("""\bPebble\b"""),
    )

    private val scanRoots = listOf("src", "docs", "kotlin-sim/src", "kotlin-sim/README.md", "README.md")
    private val textExt = setOf("kt", "kts", "ts", "md", "json")

    @Test
    fun `no user-specific paths or real dated health fixtures in tracked text`() {
        val violations = mutableListOf<String>()
        for (rootRel in scanRoots) {
            val root = File(repoRoot, rootRel)
            if (!root.exists()) continue
            root.walkTopDown()
                .onEnter { d -> d.name !in setOf("node_modules", "build", "dist", "vendor", ".gradle") }
                .filter { it.isFile && it.extension in textExt }
                .filter { it.name != "PrivacyGuardTest.kt" }
                .forEach { f ->
                    f.readLines().forEachIndexed { idx, line ->
                        for (rx in forbidden) {
                            if (rx.containsMatchIn(line)) {
                                violations += "${f.relativeTo(repoRoot)}:${idx + 1}: /${rx.pattern}/ :: ${line.trim().take(120)}"
                            }
                        }
                    }
                }
        }
        assertTrue(violations.isEmpty(), "Privacy violations:\n" + violations.joinToString("\n"))
    }
}
