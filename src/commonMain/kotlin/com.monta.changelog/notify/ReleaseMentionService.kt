package com.monta.changelog.notify

import com.monta.changelog.github.GitHubService
import com.monta.changelog.model.ChangeLog
import com.monta.changelog.printer.slack.SlackBlock
import com.monta.changelog.printer.slack.SlackMessageRequest
import com.monta.changelog.printer.slack.SlackText
import com.monta.changelog.printer.slack.SlackUserResolver
import com.monta.changelog.util.DebugLogger
import com.monta.changelog.util.json
import kotlinx.serialization.Serializable
import org.kotlincrypto.hash.sha2.SHA256

@Serializable
internal data class ReleaseSubscribersFile(
    val loginSha256: List<String> = emptyList(),
    val logins: List<String> = emptyList(),
)

/**
 * Who opted in to release mentions. The file is public, so Monta Reviews publishes each login's SHA-256 (of the
 * lowercased login, hex) rather than the login, and a contributor's login is hashed the same way to compare.
 */
internal class ReleaseSubscribers(private val loginHashes: Set<String>) {
    fun includes(login: String): Boolean = hashLogin(login) in loginHashes

    fun isEmpty(): Boolean = loginHashes.isEmpty()

    companion object {
        fun ofLogins(vararg logins: String) = ReleaseSubscribers(logins.map(::hashLogin).toSet())
    }
}

internal fun hashLogin(login: String): String = SHA256().digest(login.removePrefix("@").lowercase().encodeToByteArray())
    .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/**
 * The subscribers in a subscribers file; nobody for a missing or malformed file. Plain `logins` are still read, hashed,
 * so a file published before the hashing keeps working.
 */
internal fun parseSubscribers(text: String?): ReleaseSubscribers {
    if (text.isNullOrBlank()) return ReleaseSubscribers(emptySet())
    return try {
        val file = json.decodeFromString<ReleaseSubscribersFile>(text)
        ReleaseSubscribers((file.loginSha256.map { it.lowercase() } + file.logins.map(::hashLogin)).toSet())
    } catch (e: Exception) {
        DebugLogger.warn("⚠️  Could not parse the release subscribers file: ${e.message}")
        ReleaseSubscribers(emptySet())
    }
}

/**
 * A subscriber whose changes are in the release: the PRs they wrote or co-authored, and whether
 * they triggered the release.
 */
internal data class ReleaseMention(
    val login: String,
    val prNumbers: Set<Int>,
    val triggeredRelease: Boolean,
)

/**
 * Picks the subscribers who authored or co-authored a PR in the release, or triggered it.
 * Approving alone doesn't count: the release isn't theirs.
 *
 * A PR a bot wrote, such as Monta Factory's, has no human author to tag, so whoever queued it by
 * adding its automerge label stands in for the author: [automergeLabelers] maps such a PR's number
 * to that person's login.
 */
internal fun selectReleaseMentions(
    contributors: Collection<Contributor>,
    triggeredBy: String?,
    subscribers: ReleaseSubscribers,
    automergeLabelers: Map<Int, String> = emptyMap(),
): List<ReleaseMention> {
    val trigger = triggeredBy?.removePrefix("@")?.lowercase()
    val authored = contributors
        .filter { it.isAuthor || it.isCoAuthor }
        .mapNotNull { contributor -> contributor.login?.let { it to contributor.prNumbers.toSet() } }
    val queued = automergeLabelers.map { (prNumber, login) -> login to setOf(prNumber) }
    val mentions = (authored + queued)
        .filter { (login, _) -> subscribers.includes(login) && !GitHubService.isBotActor(login) }
        .groupBy { (login, _) -> login.lowercase() }
        .map { (key, entries) ->
            ReleaseMention(
                login = entries.first().first,
                prNumbers = entries.flatMap { it.second }.toSet(),
                triggeredRelease = key == trigger
            )
        }

    val triggerOnly = trigger != null &&
        subscribers.includes(trigger) &&
        mentions.none { it.login.lowercase() == trigger } &&
        !GitHubService.isBotActor(trigger)

    return (mentions + listOfNotNull(if (triggerOnly) ReleaseMention(triggeredBy!!.removePrefix("@"), emptySet(), true) else null))
        .sortedBy { it.login.lowercase() }
}

internal fun buildReleaseMentionLine(
    repoOwner: String,
    repoName: String,
    mention: ReleaseMention,
    prUrls: Map<Int, String?>,
    slackUserId: String,
): String {
    val parts = listOfNotNull(
        buildPrLinks(repoOwner, repoName, mention.prNumbers, prUrls).ifEmpty { null },
        if (mention.triggeredRelease) "(triggered this release)" else null
    )
    return "• <@$slackUserId> ${parts.joinToString(" ")}"
}

/**
 * The reply's plain text, which Slack shows in the notification: it names the service, since a
 * tag alone doesn't say which of many releases it was.
 */
internal fun buildReleaseMentionText(changeLog: ChangeLog): String = "Your changes are in - ${changeLog.serviceName} ${changeLog.tagName}"

/**
 * The release line under the heading: the tag, linked to the GitHub release when there is one,
 * and the stage it shipped to.
 */
internal fun buildReleaseMentionContext(changeLog: ChangeLog): String {
    val tag = changeLog.githubReleaseUrl?.let { "<$it|${changeLog.tagName}>" } ?: "`${changeLog.tagName}`"
    return listOfNotNull(tag, changeLog.stage?.lowercase()).joinToString(" · ")
}

internal fun buildReleaseMentionBlocks(changeLog: ChangeLog, lines: List<String>): List<SlackBlock> = listOf(
    SlackBlock(
        type = "section",
        text = SlackText(
            type = "mrkdwn",
            text = ":bell: *Your changes are in - ${changeLog.serviceName}*\n" +
                "${buildReleaseMentionContext(changeLog)}\n${lines.joinToString("\n")}"
        )
    )
)

/**
 * Tags the people who opted in to release mentions (listed in the subscribers file) as a reply in
 * the changelog's Slack thread. A reply rather than an edit: Slack only notifies on mentions in new
 * messages. Posts nothing when no subscriber has changes in the release.
 */
class ReleaseMentionService(
    private val slackToken: String,
    private val subscribersUrl: String,
    private val gitHubService: GitHubService,
    private val identityResolver: IdentityResolver? = null,
) {

    suspend fun mention(
        changeLog: ChangeLog,
        pullRequests: List<String>,
        slackChannel: String,
        slackThreadTs: String,
    ) {
        val subscribers = parseSubscribers(gitHubService.getRawFile(subscribersUrl))
        if (subscribers.isEmpty()) {
            DebugLogger.debug("No release subscribers, skipping release mentions")
            return
        }

        val botAuthoredPrs = mutableListOf<Int>()
        val (contributors, prUrls) = buildContributors(
            prNumbers = pullRequests.mapNotNull { it.toIntOrNull() },
            getPullRequestDetails = { prNumber ->
                gitHubService.getPullRequestDetails(changeLog.repoOwner, changeLog.repoName, prNumber).also {
                    if (GitHubService.isBotActor(it.author)) botAuthoredPrs += prNumber
                }
            },
            getPullRequestCommitMessages = { prNumber ->
                gitHubService.getPullRequestCommitMessages(changeLog.repoOwner, changeLog.repoName, prNumber)
            }
        )

        val automergeLabelers = botAuthoredPrs.mapNotNull { prNumber ->
            gitHubService.findLabelAdder(
                repoOwner = changeLog.repoOwner,
                repoName = changeLog.repoName,
                prNumber = prNumber,
                labelName = GitHubService.AUTOMERGE_LABEL
            )?.let { prNumber to it }
        }.toMap()

        val mentions = selectReleaseMentions(contributors.values, changeLog.triggeredBy, subscribers, automergeLabelers)
        if (mentions.isEmpty()) {
            DebugLogger.debug("No release subscribers have changes in this release")
            return
        }

        val identities = identityResolver?.resolveGithubIdentities(mentions.map { it.login }).orEmpty()

        // Only a real Slack mention notifies anyone, so a subscriber we can't resolve is left out.
        val lines = mentions.mapNotNull { mention ->
            val slackUserId = resolveSlackUserId(
                identity = findIdentity(mention.login, identities),
                fallbackEmail = { gitHubService.getUser(mention.login)?.email },
                lookupSlackUserId = { email -> SlackUserResolver.lookupUserIdByEmail(slackToken, email) }
            ) ?: run {
                DebugLogger.warn("⚠️  Could not find a Slack user for release subscriber ${mention.login}")
                return@mapNotNull null
            }
            buildReleaseMentionLine(changeLog.repoOwner, changeLog.repoName, mention, prUrls, slackUserId)
        }
        if (lines.isEmpty()) return

        postSlackMessage(
            slackToken = slackToken,
            request = SlackMessageRequest(
                channel = slackChannel,
                threadTs = slackThreadTs,
                text = buildReleaseMentionText(changeLog),
                blocks = buildReleaseMentionBlocks(changeLog, lines)
            )
        )
    }
}
