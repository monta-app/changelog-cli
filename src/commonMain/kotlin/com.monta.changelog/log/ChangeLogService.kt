package com.monta.changelog.log

import com.monta.changelog.git.CommandExecutor
import com.monta.changelog.git.CommitInfo
import com.monta.changelog.git.GitCommandUtil
import com.monta.changelog.git.GitService
import com.monta.changelog.git.createCommandExecutor
import com.monta.changelog.git.sorter.TagSorter
import com.monta.changelog.github.GitHubService
import com.monta.changelog.jira.AdfDocument
import com.monta.changelog.jira.buildJiraCommentDocument
import com.monta.changelog.model.ChangeLog
import com.monta.changelog.notify.IdentityResolver
import com.monta.changelog.notify.MonitoringUrl
import com.monta.changelog.notify.ReleaseMentionService
import com.monta.changelog.notify.ReleaseNotificationService
import com.monta.changelog.printer.ChangeLogPrinter
import com.monta.changelog.util.DebugLogger
import com.monta.changelog.util.GroupedCommitMap
import com.monta.changelog.util.LinkResolver
import com.monta.changelog.util.MarkdownFormatter
import com.monta.changelog.util.resolve

class ChangeLogService(
    debug: Boolean,
    private val serviceName: String,
    private val jiraAppName: String?,
    private val jiraEmail: String?,
    private val jiraToken: String?,
    tagSorter: TagSorter,
    private val githubRelease: Boolean,
    private val githubToken: String?,
    tagPattern: String?,
    pathExcludePattern: String?,
    private val jobUrl: String?,
    private val triggeredBy: String?,
    private val dockerImage: String?,
    private val imageTag: String?,
    private val previousImageTag: String?,
    private val stage: String?,
    private val deploymentStartTime: String?,
    private val deploymentEndTime: String?,
    private val deploymentUrl: String?,
    private val commentOnPrs: Boolean,
    private val commentOnJira: Boolean,
    jiraProjectBlacklist: List<String>? = null,
    deployments: String? = null,
    private val monitoringUrls: List<String>? = null,
    private val releaseNotifyChannel: String? = null,
    private val releaseNotifySlackToken: String? = null,
    identityResolveUrl: String? = null,
    releaseSubscribersUrl: String? = null,
    releaseSubscribers: String? = null,
    commandExecutor: CommandExecutor = createCommandExecutor(),
) {

    private val gitService = GitService(tagSorter, tagPattern, pathExcludePattern, GitCommandUtil(commandExecutor))
    private val gitHubService = GitHubService(githubToken)
    private val jiraService = if (jiraAppName != null && jiraEmail != null && jiraToken != null) {
        com.monta.changelog.jira.JiraService(jiraAppName, jiraEmail, jiraToken)
    } else {
        null
    }
    private val repoInfo = gitService.getRepoInfo()
    private val repositoryUrl = gitService.getRepositoryUrl()
    private val deployedSystems = com.monta.changelog.model.DeployedSystem.parseAll(deployments)
    private val jiraProjectBlacklist = normalizeProjectBlacklist(jiraProjectBlacklist)

    private val identityResolver = identityResolveUrl?.let { IdentityResolver(it) }

    private val releaseNotificationService = if (releaseNotifyChannel != null && releaseNotifySlackToken != null) {
        ReleaseNotificationService(
            slackToken = releaseNotifySlackToken,
            slackChannel = releaseNotifyChannel,
            monitoringUrls = MonitoringUrl.parseAll(monitoringUrls),
            gitHubService = gitHubService,
            identityResolver = identityResolver
        )
    } else {
        null
    }

    private val readSubscribersFile: (suspend () -> String?)? = when {
        // Passed in by changelog-cli-action, which gets the file from a private action: no token needed.
        releaseSubscribers != null -> ({ releaseSubscribers })
        releaseSubscribersUrl != null -> ({ gitHubService.getRawFile(releaseSubscribersUrl) })
        else -> null
    }

    private val releaseMentionService = if (readSubscribersFile != null && releaseNotifySlackToken != null) {
        ReleaseMentionService(
            slackToken = releaseNotifySlackToken,
            readSubscribersFile = readSubscribersFile,
            gitHubService = gitHubService,
            identityResolver = identityResolver
        )
    } else {
        null
    }

    private fun linkResolvers(
        validatedTickets: List<String>? = null,
        validatedPrs: List<String>? = null,
    ) = listOf(
        LinkResolver.Jira(
            jiraAppName = jiraAppName,
            validTickets = validatedTickets?.toSet()
        ),
        LinkResolver.Github(
            repoOwner = repoInfo.repoOwner,
            repoName = repoInfo.repoName,
            validPullRequests = validatedPrs?.toSet()
        )
    )

    init {
        if (debug) {
            DebugLogger.setLoggingLevel(DebugLogger.Level.Verbose)
        } else {
            DebugLogger.setLoggingLevel(DebugLogger.Level.Info)
        }

        DebugLogger.info("serviceName   $serviceName")
        DebugLogger.info("jiraAppName   $jiraAppName")
        if (jiraService != null) {
            DebugLogger.info("jiraValidation enabled")
        }
        DebugLogger.info("githubRelease $githubRelease")
        DebugLogger.info("repoOwner     ${repoInfo.repoOwner}")
        DebugLogger.info("repoName      ${repoInfo.repoName}")
        if (tagPattern != null) {
            DebugLogger.info("tagPattern    $tagPattern")
        }
        if (pathExcludePattern != null) {
            DebugLogger.info("pathExclude   $pathExcludePattern")
        }
        if (deployedSystems.isNotEmpty()) {
            DebugLogger.info("deployedSystems ${deployedSystems.size} (${deployedSystems.joinToString { it.name }})")
        }
        if (releaseNotifyChannel != null && releaseNotifySlackToken == null) {
            DebugLogger.warn("⚠️  Release notify channel is set but no Slack token was provided")
            DebugLogger.warn("   → Set CHANGELOG_SLACK_TOKEN to enable the release notification message")
        }
    }

    suspend fun generateFromShas(
        changeLogPrinter: ChangeLogPrinter,
        startSha: String,
        endSha: String,
    ) = generateChangeLog(
        changeLogPrinter = changeLogPrinter,
        commitInfo = gitService.getCommits(
            startSha = startSha,
            endSha = endSha
        )
    )

    suspend fun generateFromTags(
        changeLogPrinter: ChangeLogPrinter,
        fromTag: String,
        toTag: String,
    ) = generateChangeLog(
        changeLogPrinter = changeLogPrinter,
        commitInfo = gitService.getCommitsBetweenTags(
            fromTag = fromTag,
            toTag = toTag
        )
    )

    suspend fun generate(
        changeLogPrinter: ChangeLogPrinter,
    ) = generateChangeLog(
        changeLogPrinter = changeLogPrinter,
        commitInfo = gitService.getCommits()
    )

    private suspend fun generateChangeLog(
        changeLogPrinter: ChangeLogPrinter,
        commitInfo: CommitInfo,
    ) {
        // Extract PRs and their bodies from ALL commits (including merge commits)
        val prInfos = extractPullRequestsFromCommitShas(commitInfo.commits, commitInfo.allCommitShas)

        // If the triggering actor is a bot, try to find the real person
        // by looking at who added the automerge label on the most recent PR
        val resolvedTriggeredBy = if (triggeredBy != null && triggeredBy.contains("[bot]")) {
            val prNumber = prInfos.maxByOrNull { it.number }?.number
            if (prNumber != null) {
                val labelAdder = gitHubService.findLabelAdder(
                    repoOwner = repoInfo.repoOwner,
                    repoName = repoInfo.repoName,
                    prNumber = prNumber,
                    labelName = GitHubService.AUTOMERGE_LABEL
                )
                if (labelAdder != null) {
                    DebugLogger.info("Resolved bot actor '$triggeredBy' to real user '$labelAdder' (added automerge label on PR #$prNumber)")
                    labelAdder
                } else {
                    triggeredBy
                }
            } else {
                triggeredBy
            }
        } else {
            triggeredBy
        }

        // Fetch the user's real name from GitHub if triggeredBy is provided
        val triggeredByName = if (resolvedTriggeredBy != null) {
            gitHubService.getUserName(resolvedTriggeredBy)
        } else {
            null
        }

        // Extract and validate pull requests
        val extractedPrs = prInfos.map { it.number.toString() }.distinct().sortedBy { it.toIntOrNull() ?: 0 }

        // Warn if no PRs were detected but we have commits
        if (extractedPrs.isEmpty() && commitInfo.commits.isNotEmpty()) {
            val totalCommits = commitInfo.allCommitShas.size
            val nonMergeCommits = commitInfo.commits.size
            val mergeCommits = totalCommits - nonMergeCommits

            DebugLogger.warn("⚠️  No pull requests detected in changelog")
            DebugLogger.warn("   → Found $totalCommits total commit(s): $nonMergeCommits non-merge + $mergeCommits merge commit(s)")
            DebugLogger.warn("   → No associated PRs detected from any of these commits")

            if (githubToken.isNullOrBlank()) {
                DebugLogger.warn("   → Root cause: Missing GitHub token")
                DebugLogger.warn("     • Set CHANGELOG_GITHUB_TOKEN or --github-token to enable PR lookup via API")
                DebugLogger.warn("     • Without a token, we cannot fetch PR information from GitHub's API")
                DebugLogger.warn("     • We can only detect PRs if commit messages contain references (e.g., #123)")
            } else {
                DebugLogger.warn("   → Root cause: PRs not found (token is present)")
                DebugLogger.warn("     • Commits may have been pushed directly without PRs (not recommended)")
                DebugLogger.warn("     • PR references may be missing from commit messages (e.g., #123)")
                DebugLogger.warn("     • Or the GitHub API lookup failed to find associated PRs")
            }
        }

        val validatedPrs = if (extractedPrs.isNotEmpty()) {
            gitHubService.filterValidPullRequests(
                repoOwner = repoInfo.repoOwner,
                repoName = repoInfo.repoName,
                prNumbers = extractedPrs
            )
        } else {
            extractedPrs
        }

        // Extract and validate JIRA tickets
        val extractedTickets = extractJiraTickets(commitInfo.commits, prInfos)
        val validatedTickets = if (jiraService != null && extractedTickets.isNotEmpty()) {
            jiraService.filterValidTickets(extractedTickets)
        } else {
            if (jiraService == null && extractedTickets.isNotEmpty()) {
                DebugLogger.warn("⚠️  Skipping JIRA ticket validation - credentials not provided")
                DebugLogger.warn("   → Set CHANGELOG_JIRA_EMAIL and CHANGELOG_JIRA_TOKEN to enable JIRA validation")
                DebugLogger.warn("   → Without validation, invalid JIRA ticket references may appear in changelogs")
                DebugLogger.warn("   → Found ${extractedTickets.size} JIRA ticket(s) that will not be validated: ${extractedTickets.joinToString()}")
            }
            extractedTickets
        }

        val changeLog = ChangeLog(
            serviceName = serviceName,
            jiraAppName = jiraAppName,
            tagName = commitInfo.tagName,
            previousTagName = commitInfo.previousTagName,
            repoOwner = repoInfo.repoOwner,
            repoName = repoInfo.repoName,
            repositoryUrl = repositoryUrl,
            groupedCommitMap = commitInfo.toGroupedCommitMap(),
            pullRequests = validatedPrs,
            jiraTickets = validatedTickets,
            nonConventionalCommits = commitInfo.nonConventionalCommits,
            jobUrl = jobUrl,
            triggeredBy = resolvedTriggeredBy,
            triggeredByName = triggeredByName,
            dockerImage = dockerImage,
            imageTag = imageTag,
            previousImageTag = previousImageTag,
            stage = stage,
            deploymentStartTime = deploymentStartTime,
            deploymentEndTime = deploymentEndTime,
            deploymentUrl = deploymentUrl,
            deployedSystems = deployedSystems
        )

        if (githubRelease) {
            changeLog.githubReleaseUrl = gitHubService.createOrUpdateRelease(
                linkResolvers = linkResolvers(
                    validatedTickets = validatedTickets,
                    validatedPrs = validatedPrs
                ),
                changeLog = changeLog
            )
        }

        if (releaseNotificationService != null) {
            releaseNotificationService.notify(
                changeLog = changeLog,
                pullRequests = validatedPrs
            )
        }

        val printResult = changeLogPrinter.print(
            linkResolvers(
                validatedTickets = validatedTickets,
                validatedPrs = validatedPrs
            ),
            changeLog
        )

        DebugLogger.info("Print result: slackUrl=${printResult?.slackMessageUrl}, commentOnPrs=$commentOnPrs, stage=${changeLog.stage}")

        val slackChannel = printResult?.slackChannel
        val slackThreadTs = printResult?.slackThreadTs
        if (isReleaseStage(changeLog) && slackChannel != null && slackThreadTs != null) {
            releaseMentionService?.mention(
                changeLog = changeLog,
                pullRequests = validatedPrs,
                slackChannel = slackChannel,
                slackThreadTs = slackThreadTs
            )
        }

        // Comment on PRs for production deployments
        if (shouldCommentOnPRs(changeLog, printResult)) {
            commentOnPullRequests(
                changeLog = changeLog,
                printResult = printResult!!,
                linkResolvers = linkResolvers(
                    validatedTickets = validatedTickets,
                    validatedPrs = validatedPrs
                )
            )
        }

        // Comment on JIRA tickets for production deployments
        if (shouldCommentOnJira(changeLog, printResult)) {
            commentOnJiraTickets(
                changeLog = changeLog,
                printResult = printResult!!,
                linkResolvers = linkResolvers(
                    validatedTickets = validatedTickets,
                    validatedPrs = validatedPrs
                )
            )
        }
    }

    private suspend fun extractPullRequestsFromCommitShas(
        commits: List<com.monta.changelog.model.Commit>,
        commitShas: List<String>,
    ): List<com.monta.changelog.github.GitHubService.PullRequestInfo> {
        val prRegex = Regex("#(\\d+)")
        val allPrInfos = mutableListOf<com.monta.changelog.github.GitHubService.PullRequestInfo>()

        for (commitSha in commitShas) {
            // Extract PRs from commit message using regex (works without GitHub token)
            val commit = commits.find { it.sha == commitSha }
            if (commit != null) {
                val prsFromMessage = prRegex.findAll(commit.message).map { it.groupValues[1].toInt() }.toList()
                if (prsFromMessage.isNotEmpty()) {
                    DebugLogger.debug("Found PR(s) in message for ${commitSha.take(7)}: ${prsFromMessage.joinToString()}")
                    allPrInfos.addAll(prsFromMessage.map { com.monta.changelog.github.GitHubService.PullRequestInfo(it, "") })
                }
            }

            // Query GitHub API to find associated PRs (especially important for merge commits)
            val prsFromApi = gitHubService.getPullRequestsForCommit(
                repoOwner = repoInfo.repoOwner,
                repoName = repoInfo.repoName,
                commitSha = commitSha
            )

            if (prsFromApi.isNotEmpty()) {
                DebugLogger.debug("Found PR(s) from API for ${commitSha.take(7)}: ${prsFromApi.map { it.number }.joinToString()}")
            }

            allPrInfos.addAll(prsFromApi)
        }

        // Deduplicate by PR number, preferring entries with bodies
        val uniquePrs = allPrInfos.groupBy { it.number }.map { (_, infos) ->
            infos.firstOrNull { it.body.isNotEmpty() } ?: infos.first()
        }

        DebugLogger.debug("Total PRs extracted from ${commitShas.size} commits (including merge commits): ${uniquePrs.map { it.number }.sorted()}")

        return uniquePrs
    }

    private fun extractJiraTickets(
        commits: List<com.monta.changelog.model.Commit>,
        prInfos: List<com.monta.changelog.github.GitHubService.PullRequestInfo>,
    ): List<String> {
        val jiraIdRegex = Regex("[A-Z]{2,}-\\d+")
        val jiraUrlRegex = Regex("https://[^/]+\\.atlassian\\.net/browse/([A-Z]{2,}-\\d+)")

        // Extract from commits
        val ticketsFromCommits = commits.flatMap { commit ->
            val fullText = "${commit.message}\n${commit.body}"
            val ticketsFromIds = jiraIdRegex.findAll(fullText).map { it.value }
            val ticketsFromUrls = jiraUrlRegex.findAll(fullText).map { it.groupValues[1] }
            (ticketsFromIds + ticketsFromUrls).toList()
        }

        // Extract from PR bodies
        val ticketsFromPRs = prInfos.flatMap { prInfo ->
            val ticketsFromIds = jiraIdRegex.findAll(prInfo.body).map { it.value }
            val ticketsFromUrls = jiraUrlRegex.findAll(prInfo.body).map { it.groupValues[1] }
            val tickets = (ticketsFromIds + ticketsFromUrls).toList()
            if (tickets.isNotEmpty()) {
                DebugLogger.debug("Found JIRA ticket(s) in PR #${prInfo.number}: ${tickets.joinToString()}")
            }
            tickets
        }

        return (ticketsFromCommits + ticketsFromPRs)
            .distinct()
            .sorted()
    }

    private fun CommitInfo.toGroupedCommitMap(): GroupedCommitMap = this.commits
        // Group them up by the scope
        .groupBy { commit ->
            commit.scope.toReadableScope()
        }
        // Then the real work begins
        .map { (scope, commits) ->
            // Then after we've grouped our commits by scope we need to further sort them by
            // Type as there is a sorting order there
            scope to commits
                // So first we start off by grouping by type
                .groupBy { commit ->
                    commit.type
                }
                // Then we turn that into a list (as only these are sortable)
                .toList()
                .sortedBy { (type, _) ->
                    type.sortOrder
                }
                .toMap()
        }
        // Sort by the scope (in this instance null will be first)
        .sortedBy { (scope, _) ->
            scope
        }
        // Then back to a map (hopefully in the correct order)
        .toMap()

    private fun String?.toReadableScope(): String? = this?.split("-")
        ?.joinToString(" ") { joinString ->
            joinString.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
        ?.replace(" Api", " API", true)

    /**
     * Determines if we should comment on PRs for this deployment.
     * Requirements:
     * - commentOnPrs flag is enabled
     * - Stage is "production" or "internal" (case insensitive)
     * - Print result includes a Slack message URL
     *
     * Deployment start/end times are NOT required (they only affect wording).
     * Logs warnings when flag is enabled but conditions aren't met.
     */
    internal fun shouldCommentOnPRs(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult?,
    ): Boolean {
        if (!commentOnPrs) {
            return false
        }

        // Flag is enabled, validate all conditions and log warnings for missing requirements
        return validateCommentConditions(changeLog, printResult)
    }

    private fun validateCommentConditions(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult?,
    ): Boolean {
        val isValidStage = isReleaseStage(changeLog)
        val hasSlackUrl = printResult?.slackMessageUrl != null

        return when {
            !isValidStage -> {
                logInvalidStageWarning(changeLog.stage)
                false
            }
            !hasSlackUrl -> {
                logMissingSlackUrlWarning()
                false
            }
            else -> true
        }
    }

    private fun isReleaseStage(changeLog: ChangeLog) = changeLog.stage?.lowercase() in listOf("production", "internal")

    private fun logInvalidStageWarning(stage: String?) {
        DebugLogger.warn("⚠️  PR commenting is enabled but stage is not 'production' or 'internal' (current: '${stage ?: "not set"}')")
        DebugLogger.warn("   → Set stage to 'production' or 'internal', or disable --comment-on-prs")
    }

    private fun logMissingSlackUrlWarning() {
        DebugLogger.warn("⚠️  PR commenting is enabled but Slack message URL is not available")
        DebugLogger.warn("   → This likely means Slack output is not configured or failed")
    }

    /**
     * Determines if we should comment on JIRA tickets for this deployment.
     * Requirements:
     * - commentOnJira flag is enabled
     * - JIRA service is available (credentials provided)
     * - Stage is "production" or "internal" (case insensitive)
     * - Deployment start and end times are available
     * - Print result includes a Slack message URL
     *
     * Logs warnings when flag is enabled but conditions aren't met.
     */
    internal fun shouldCommentOnJira(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult?,
    ): Boolean {
        if (!commentOnJira) {
            return false
        }

        // Check if JIRA service is available
        if (jiraService == null) {
            DebugLogger.warn("⚠️  JIRA commenting is enabled but JIRA credentials not provided")
            DebugLogger.warn("   → Set CHANGELOG_JIRA_EMAIL, CHANGELOG_JIRA_TOKEN, and CHANGELOG_JIRA_APP_NAME")
            return false
        }

        // Reuse the same validation as PR commenting
        return validateCommentConditions(changeLog, printResult)
    }

    /**
     * Comments on all PRs included in this release with deployment information and changelog.
     */
    private suspend fun commentOnPullRequests(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
        linkResolvers: List<LinkResolver>,
    ) {
        if (changeLog.pullRequests.isEmpty()) {
            DebugLogger.debug("No pull requests to comment on")
            return
        }

        DebugLogger.info("Commenting on ${changeLog.pullRequests.size} pull request(s) with production deployment info")

        val commentBody = buildPRComment(
            changeLog = changeLog,
            printResult = printResult,
            linkResolvers = linkResolvers
        )

        changeLog.pullRequests.forEach { prNumber ->
            gitHubService.commentOnPullRequest(
                repoOwner = repoInfo.repoOwner,
                repoName = repoInfo.repoName,
                prNumber = prNumber,
                commentBody = commentBody
            )
        }
    }

    /**
     * Determines if this is a service deployment (has Docker image info).
     * Services show "Deployment pending" when timing is missing.
     * Libraries just show "Released" without the pending indicator.
     */
    private fun isServiceDeployment(changeLog: ChangeLog): Boolean = changeLog.dockerImage != null ||
        changeLog.imageTag != null ||
        changeLog.deployedSystems.isNotEmpty()

    /**
     * Builds comment header with title and description based on deployment status.
     */
    private fun buildCommentHeader(
        changeLog: ChangeLog,
        hasDeploymentTiming: Boolean,
        context: String,
    ): String {
        val title = if (hasDeploymentTiming) {
            "🚀 Production Deployment"
        } else {
            "🚀 Production Release (Deployment Pending)"
        }
        val description = if (hasDeploymentTiming) {
            "This $context was deployed to production"
        } else {
            "This $context was included in a production release and is awaiting deployment"
        }
        return "## $title\n\n$description - release **${changeLog.tagName}**\n\n---\n"
    }

    /**
     * Builds changelog content section with grouped commits.
     */
    private fun buildChangelogSection(
        changeLog: ChangeLog,
        linkResolvers: List<LinkResolver>,
        markdownFormatter: MarkdownFormatter,
    ): String = buildString {
        changeLog.groupedCommitMap.forEach { (scope, commitsGroupedByType) ->
            if (scope != null) {
                appendLine("**${scope.replaceFirstChar { it.uppercaseChar() }}**")
                appendLine()
            }
            commitsGroupedByType.forEach { (type, commits) ->
                appendLine("${type.emoji} **${type.title}**")
                appendLine()
                commits.forEach { commit ->
                    val resolvedMessage = linkResolvers.resolve(
                        markdownFormatter = markdownFormatter,
                        message = commit.message
                    )
                    appendLine("- $resolvedMessage")
                }
                appendLine()
            }
        }
    }

    /**
     * Builds deployment status text (Deployed/Released with timing/pending indicator).
     */
    private fun buildDeploymentStatusText(
        changeLog: ChangeLog,
        hasDeploymentTiming: Boolean,
        boldFormatting: Boolean,
    ): String {
        val stageText = changeLog.stage?.let {
            val stage = it.replaceFirstChar { char -> char.uppercaseChar() }
            if (boldFormatting) " to **$stage**" else " to $stage"
        } ?: ""

        val windowLabel = deploymentWindowLabel(changeLog)
        return when {
            hasDeploymentTiming && windowLabel != null -> {
                formatText("Deployed$stageText $windowLabel", boldFormatting)
            }
            isServiceDeployment(changeLog) -> {
                formatText("Released$stageText • ⏳ Deployment pending", boldFormatting)
            }
            else -> {
                formatText("Released$stageText", boldFormatting)
            }
        }
    }

    /**
     * Formats text with optional bold markdown.
     */
    private fun formatText(text: String, bold: Boolean): String = if (bold) "*$text*" else text

    /**
     * Builds comment footer with deployment status and links.
     */
    private fun buildCommentFooter(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
        hasDeploymentTiming: Boolean,
        boldFormatting: Boolean = true,
    ): String = buildString {
        appendLine("---")
        appendLine()

        append(buildDeploymentStatusText(changeLog, hasDeploymentTiming, boldFormatting))

        val links = buildCommentLinks(changeLog, printResult)
        if (links.isNotEmpty()) {
            append(" • ${links.joinToString(" • ")}")
        }
    }

    /**
     * Builds list of comment links (Repository, Changeset, etc.).
     */
    private fun buildCommentLinks(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
    ): List<String> = buildList {
        changeLog.repositoryUrl?.let { add("[Repository]($it)") }

        if (changeLog.previousTagName != null && changeLog.repositoryUrl != null) {
            val compareUrl = "${changeLog.repositoryUrl}/compare/${changeLog.previousTagName}...${changeLog.tagName}"
            add("[Changeset]($compareUrl)")
        }

        changeLog.deploymentUrl?.let { add("[Deployment]($it)") }
        changeLog.jobUrl?.let { add("[Job]($it)") }
        printResult.slackMessageUrl?.let { add("[Slack]($it)") }
    }

    /**
     * Builds the PR comment body with deployment information and changelog.
     */
    internal fun buildPRComment(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
        linkResolvers: List<LinkResolver>,
    ): String = buildString {
        val hasDeploymentTiming = effectiveDeploymentWindow(changeLog) != null

        append(buildCommentHeader(changeLog, hasDeploymentTiming, "PR"))
        appendLine()
        append(buildChangelogSection(changeLog, linkResolvers, MarkdownFormatter.GitHub))
        append(deployedSystemsSection(changeLog))
        append(foldableLinkSection("Deployed tickets", jiraTicketLinks(changeLog)))
        append(foldableLinkSection("Pull requests", pullRequestLinks(changeLog)))
        append(buildCommentFooter(changeLog, printResult, hasDeploymentTiming, boldFormatting = true))
    }

    /**
     * Builds JIRA-specific comment header.
     */
    private fun buildJiraCommentHeader(
        changeLog: ChangeLog,
        hasDeploymentTiming: Boolean,
    ): String {
        val title = if (hasDeploymentTiming) {
            "🚀 Production Deployment"
        } else {
            "🚀 Production Release (Deployment Pending)"
        }
        val description = if (hasDeploymentTiming) {
            "This ticket was deployed to production"
        } else {
            "This ticket was included in a production release and is awaiting deployment"
        }
        return "## $title\n$description - **${changeLog.serviceName}** ${changeLog.tagName}\n\n---"
    }

    /**
     * Builds the JIRA comment as an ADF document: the markdown header, changelog and
     * footer are converted line-by-line, while deployed systems, tickets and PRs render
     * as native collapsible expand panels.
     */
    internal fun buildJiraComment(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
        linkResolvers: List<LinkResolver>,
    ): AdfDocument {
        val hasDeploymentTiming = effectiveDeploymentWindow(changeLog) != null

        return buildJiraCommentDocument(
            headerMarkdown = buildJiraCommentHeader(changeLog, hasDeploymentTiming),
            changelogMarkdown = buildChangelogSection(changeLog, linkResolvers, MarkdownFormatter.GitHub),
            footerMarkdown = buildCommentFooter(changeLog, printResult, hasDeploymentTiming, boldFormatting = false),
            changeLog = changeLog
        )
    }

    /**
     * Comments on all JIRA tickets included in this release with deployment information and changelog.
     */
    private suspend fun commentOnJiraTickets(
        changeLog: ChangeLog,
        printResult: com.monta.changelog.printer.ChangeLogPrinter.PrintResult,
        linkResolvers: List<LinkResolver>,
    ) {
        if (changeLog.jiraTickets.isEmpty()) {
            DebugLogger.debug("No JIRA tickets to comment on")
            return
        }

        val (ticketsToComment, blacklistedTickets) = partitionByProjectBlacklist(
            tickets = changeLog.jiraTickets,
            blacklist = jiraProjectBlacklist
        )

        if (blacklistedTickets.isNotEmpty()) {
            DebugLogger.info(
                "Skipping ${blacklistedTickets.size} JIRA ticket(s) in blacklisted project(s): " +
                    blacklistedTickets.joinToString()
            )
        }

        if (ticketsToComment.isEmpty()) {
            DebugLogger.debug("No JIRA tickets to comment on after applying project blacklist")
            return
        }

        DebugLogger.info("Commenting on ${ticketsToComment.size} JIRA ticket(s) with production deployment info")

        val commentAdf = buildJiraComment(
            changeLog = changeLog,
            printResult = printResult,
            linkResolvers = linkResolvers
        )

        ticketsToComment.forEach { ticketKey ->
            jiraService!!.commentOnTicket(
                ticketKey = ticketKey,
                body = commentAdf
            )
        }
    }

    companion object {
        internal fun normalizeProjectBlacklist(blacklist: List<String>?): Set<String> = blacklist
            .orEmpty()
            .mapNotNull { it.trim().uppercase().ifEmpty { null } }
            .toSet()

        // A ticket's project key is the prefix before the "-" (ABC-123 -> ABC); matched case-insensitively.
        internal fun partitionByProjectBlacklist(
            tickets: List<String>,
            blacklist: Set<String>,
        ): Pair<List<String>, List<String>> = tickets.partition { ticketKey ->
            ticketKey.substringBefore("-").uppercase() !in blacklist
        }
    }
}
