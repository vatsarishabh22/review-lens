package io.github.vatsarishabh22.reviewlens

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** GitHub's calls stay bounded, through the transport every host shares; which files may reach a host's package is LayersTest's. */
class HostBoundaryTest {
    private val github = Path.of("src/main/kotlin/io/github/vatsarishabh22/reviewlens/host/github")
    private val http = Path.of("src/main/kotlin/io/github/vatsarishabh22/reviewlens/host/http")

    @Test
    fun `every call to GitHub goes through the one send that bounds it`() {
        val client = Files.readString(github.resolve("GitHubClient.kt"))
        assertEquals("the client runs no CLI and opens no connection of its own", listOf(false, false), listOf("runCli(" in client, "HttpClient" in client))
        val api = Files.readAllLines(github.resolve("GitHubApi.kt")).map { it.trim() }
        val transport = Files.readAllLines(http.resolve("HostHttp.kt")).map { it.trim() }
        assertEquals("GitHub's calls go through the shared transport's one send", listOf(0, 1), listOf(api, transport).map { f -> f.count { "sendAsync(" in it } })
        check(transport.any { it.startsWith("call.get(waitMs") }) // a wall-clock stop, however the answer trickles in
        assertEquals("the token goes into the Authorization header and nowhere else", 1, api.count { "\$token" in it || "\$sent" in it })
        // the value itself, by name: never into a log line, a failure or a template; only to the dialect and the token source
        val name = Regex("""\b(sent|token)\b""")
        val leaks = (api + transport).filter { line -> name.containsMatchIn(line) && listOf("logger", "CliException(", "stopped(", "\$sent", "\${sent", "\${token").any { it in line } }
        assertEquals("the token reaches no log line or failure", emptyList<String>(), leaks)
        assertEquals("the transport hands it only to the dialect's headers and the token source", 0, transport.count { "\$token" in it || "\$sent" in it })
    }
}
