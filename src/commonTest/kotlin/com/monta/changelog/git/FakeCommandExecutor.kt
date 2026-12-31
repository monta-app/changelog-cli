package com.monta.changelog.git

internal class FakeCommandExecutor(
    private val remoteUrl: String? = "git@github.com:monta-app/changelog-cli.git",
    private val tags: List<String> = emptyList(),
    private val headSha: String = "head",
    private val logs: Map<String, List<String>> = emptyMap(),
    private val filesInCommit: Map<String, List<String>> = emptyMap(),
) : CommandExecutor {

    val commands = mutableListOf<String>()

    override fun execute(command: String): List<String> {
        commands += command
        return when {
            command == "git config --get remote.origin.url" -> listOfNotNull(remoteUrl)
            command == "git tag" -> tags
            command == "git rev-parse --verify HEAD" -> listOf(headSha)
            command.startsWith("git diff-tree ") -> filesInCommit[command.split(" ")[4]].orEmpty()
            command.startsWith("git log ") -> {
                val range = command.substringAfterLast("' ", missingDelimiterValue = "")
                logs[range] ?: error("unexpected log range '$range'")
            }
            else -> error("unexpected command: $command")
        }
    }
}

internal fun gitLogEntry(
    sha: String,
    subject: String,
    body: String = subject,
    parents: String = "p0",
): List<String> = listOf(
    listOf(sha, subject, parents, "Ada", "ada@example.com", "2026-12-01T10:00:00Z", "Ada", "ada@example.com", "2026-12-01T10:00:00Z")
        .joinToString("\u001E")
) + body.lines() + listOf("", "---COMMIT-BODY-END---")
