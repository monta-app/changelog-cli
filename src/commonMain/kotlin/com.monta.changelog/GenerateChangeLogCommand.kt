package com.monta.changelog

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.cooccurring
import com.github.ajalt.clikt.parameters.groups.groupChoice
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.options.versionOption
import com.monta.changelog.log.ChangeLogService
import com.monta.changelog.model.VersionMode
import com.monta.changelog.printer.ChangeLogPrinter
import com.monta.changelog.printer.ConsoleChangeLogPrinter
import com.monta.changelog.printer.slack.SlackChangeLogPrinter
import com.monta.changelog.util.DebugLogger
import kotlinx.coroutines.runBlocking

class GenerateChangeLogCommand : CliktCommand() {
    init {
        versionOption(Version.format())
    }

    private val banner = """
 __    __   ______   __   __   ______  ______
/\ "-./  \ /\  __ \ /\ "-.\ \ /\__  _\/\  __ \
\ \ \-./\ \\ \ \/\ \\ \ \-.  \\/_/\ \/\ \  __ \
 \ \_\ \ \_\\ \_____\\ \_\\"\_\  \ \_\ \ \_\ \_\
  \/_/  \/_/ \/_____/ \/_/ \/_/   \/_/  \/_/\/_/
    """.trimIndent()

    private val debug: Boolean by option(
        help = "Enables debug logging"
    ).flag(
        secondaryNames = arrayOf("--debug", "-D"),
        default = false
    )

    private val serviceName: String by option(
        help = "Name of the service used for generating the changelog",
        envvar = "CHANGELOG_SERVICE_NAME"
    ).required()

    private val githubRelease: Boolean by option(
        help = "If enabled this will create a release on github with a newly generated changelog",
        envvar = "CHANGELOG_GITHUB_RELEASE"
    ).flag("--github-release", "-R", default = false)

    private val githubToken: String? by option(
        help = "Github Token used for creating releases",
        envvar = "CHANGELOG_GITHUB_TOKEN"
    )

    private val jiraAppName: String? by option(
        help = "Name of the Jira app used for generating Jira issue urls (optional)",
        envvar = "CHANGELOG_JIRA_APP_NAME"
    )

    private val jiraEmail: String? by option(
        help = "Email address for Jira API authentication (optional, required with jira-token for validation)",
        envvar = "CHANGELOG_JIRA_EMAIL"
    )

    private val jiraToken: String? by option(
        help = "Jira API token for validating tickets exist (optional)",
        envvar = "CHANGELOG_JIRA_TOKEN"
    )

    private val versionMode: String? by option(
        help = "Which version format is used in the tags (options: SemVer,DateVer) defaults to DateVer",
        envvar = "CHANGELOG_VERSION_MODE"
    )

    private val tagPattern: String? by option(
        help = "Regex pattern used for matching tag patterns (group 1 in the pattern should match the 'version')",
        envvar = "CHANGELOG_GITHUB_TAG_PATTERN"
    )

    private val pathExcludePattern: String? by option(
        help = "Regex pattern used for matching file patch for which commits should not be included. I.e. if a commit only contains files that match this, it will not be in the change log",
        envvar = "CHANGELOG_GITHUB_PATH_EXCLUDE_PATTERN"
    )

    private val jobUrl: String? by option(
        help = "URL to the CI/CD job that triggered this changelog generation (optional)",
        envvar = "CHANGELOG_JOB_URL"
    )

    private val triggeredBy: String? by option(
        help = "GitHub username of the person who triggered the job (optional)",
        envvar = "CHANGELOG_TRIGGERED_BY"
    )

    private val dockerImage: String? by option(
        help = "Docker image repository URL (e.g., 077199819609.dkr.ecr.eu-west-1.amazonaws.com/geo-production) (optional)",
        envvar = "CHANGELOG_DOCKER_IMAGE"
    )

    private val imageTag: String? by option(
        help = "Current Docker image tag being deployed (e.g., commit SHA) (optional)",
        envvar = "CHANGELOG_IMAGE_TAG"
    )

    private val previousImageTag: String? by option(
        help = "Previous Docker image tag for rollback reference (optional)",
        envvar = "CHANGELOG_PREVIOUS_IMAGE_TAG"
    )

    private val stage: String? by option(
        help = "Deployment stage/environment (e.g., dev, staging, production) (optional)",
        envvar = "CHANGELOG_STAGE"
    )

    private val deploymentStartTime: String? by option(
        help = "Timestamp when the deployment started (ISO 8601 format) (optional)",
        envvar = "CHANGELOG_DEPLOYMENT_START_TIME"
    )

    private val deploymentEndTime: String? by option(
        help = "Timestamp when the deployment finished (ISO 8601 format) (optional)",
        envvar = "CHANGELOG_DEPLOYMENT_END_TIME"
    )

    private val deploymentUrl: String? by option(
        help = "URL to the deployment system (e.g., ArgoCD, Cloudflare, etc.) (optional)",
        envvar = "CHANGELOG_DEPLOYMENT_URL"
    )

    private val commentOnPrs: Boolean by option(
        "--comment-on-prs",
        help = "Comment on PRs with production deployment information (requires stage=production and deployment times)",
        envvar = "CHANGELOG_COMMENT_ON_PRS"
    ).flag(default = false)

    private val commentOnJira: Boolean by option(
        "--comment-on-jira",
        help = "Comment on JIRA tickets with production deployment information (requires stage=production and deployment times)",
        envvar = "CHANGELOG_COMMENT_ON_JIRA"
    ).flag(default = false)

    private val jiraProjectBlacklist: List<String>? by option(
        "--jira-project-blacklist",
        help = "Comma-separated JIRA project keys (e.g. CUST,PARTNER) to skip when commenting on JIRA; " +
            "other tickets in the release are unaffected (optional)",
        envvar = "CHANGELOG_JIRA_PROJECT_BLACKLIST"
    ).split(",")

    private val deployments: String? by option(
        help = "JSON array of systems deployed in this release. Each entry: name (required), revision (git SHA), " +
            "start and end (ISO 8601 UTC, e.g. 2026-08-26T08:19:18Z), status, url. Unknown fields are ignored and " +
            "malformed input is dropped. Typically the output of the deploy pipeline's rollout wait (optional)",
        envvar = "CHANGELOG_DEPLOYMENTS"
    )

    private val monitoringUrls: List<String>? by option(
        help = "Comma-separated list of dashboard/monitoring URLs to post in the release notification. " +
            "Each entry can be a bare URL or 'Label|https://url' (optional)",
        envvar = "CHANGELOG_MONITORING_URLS"
    ).split(",")

    private val releaseNotifyChannel: String? by option(
        help = "Slack channel ID or name to post a release notification to, tagging PR authors/approvers and " +
            "linking the monitoring URLs (optional, requires CHANGELOG_SLACK_TOKEN)",
        envvar = "CHANGELOG_RELEASE_NOTIFY_CHANNEL"
    )

    private val releaseNotifySlackToken: String? by option(
        help = "Slack token used for posting the release notification message (falls back to the token used for --output slack)",
        envvar = "CHANGELOG_SLACK_TOKEN"
    )

    private val identityResolveUrl: String? by option(
        help = "URL of an internal identity-resolution API that maps GitHub logins to Slack user IDs/emails, " +
            "used to tag contributors in the release notification more reliably than their public GitHub " +
            "profile email. Omit to skip this resolution step (optional)",
        envvar = "CHANGELOG_IDENTITY_RESOLVE_URL"
    )

    private val releaseSubscribersUrl: String by option(
        help = "GitHub contents API URL of a JSON file ({\"logins\": [...]}) listing the GitHub logins of people who want " +
            "to be tagged in the changelog's Slack thread when a production release ships their changes. Read with " +
            "CHANGELOG_GITHUB_TOKEN; set it empty to turn release mentions off",
        envvar = "CHANGELOG_RELEASE_SUBSCRIBERS_URL"
    ).default(DEFAULT_RELEASE_SUBSCRIBERS_URL)

    private val releaseSubscribers: String? by option(
        help = "Contents of the release subscribers file ({\"logins\": [...]}). When set, it is used instead of reading " +
            "CHANGELOG_RELEASE_SUBSCRIBERS_URL; changelog-cli-action passes it from the private release-subscribers " +
            "action, since a job's own token can't read another private repo",
        envvar = "CHANGELOG_RELEASE_SUBSCRIBERS"
    )

    private val output: PrintingConfig by option(
        help = "Name of the output used for printing the log (defaults to console)",
        envvar = "CHANGELOG_OUTPUT"
    ).groupChoice(
        choices = mapOf(
            "console" to ConsolePrintingConfig(),
            "slack" to SlackPrintingConfig(),
            "slack-json" to SlackJsonPrintingConfig()
        )
    ).required()

    private val commitShaOptions by CommitShaOptions().cooccurring()
    private val tagOptions by TagOptions().cooccurring()

    override fun run() {
        runBlocking {
            DebugLogger.info("\n" + banner)
            DebugLogger.info(Version.format())

            val versionMode = VersionMode.fromString(versionMode) ?: VersionMode.DateVer

            val changeLogService = ChangeLogService(
                debug = debug,
                serviceName = serviceName,
                jiraAppName = jiraAppName.valueOrNull(),
                jiraEmail = jiraEmail.valueOrNull(),
                jiraToken = jiraToken.valueOrNull(),
                tagSorter = versionMode.sorter,
                githubRelease = githubRelease,
                githubToken = githubToken.valueOrNull(),
                tagPattern = tagPattern.valueOrNull(),
                pathExcludePattern = pathExcludePattern.valueOrNull(),
                jobUrl = jobUrl.valueOrNull(),
                triggeredBy = triggeredBy.valueOrNull(),
                dockerImage = dockerImage.valueOrNull(),
                imageTag = imageTag.valueOrNull(),
                previousImageTag = previousImageTag.valueOrNull(),
                stage = stage.valueOrNull(),
                deploymentStartTime = deploymentStartTime.valueOrNull(),
                deploymentEndTime = deploymentEndTime.valueOrNull(),
                deploymentUrl = deploymentUrl.valueOrNull(),
                commentOnPrs = commentOnPrs,
                commentOnJira = commentOnJira,
                jiraProjectBlacklist = jiraProjectBlacklist?.filter { it.isNotBlank() },
                deployments = deployments.valueOrNull(),
                monitoringUrls = monitoringUrls?.filter { it.isNotBlank() },
                releaseNotifyChannel = releaseNotifyChannel.valueOrNull(),
                releaseNotifySlackToken = releaseNotifySlackToken.valueOrNull(),
                identityResolveUrl = identityResolveUrl.valueOrNull(),
                releaseSubscribersUrl = releaseSubscribersUrl.valueOrNull(),
                releaseSubscribers = releaseSubscribers.valueOrNull()
            )

            val commitShaOptions = commitShaOptions
            val tagOptions = tagOptions

            when {
                commitShaOptions != null -> {
                    changeLogService.generateFromShas(
                        startSha = commitShaOptions.startSha,
                        endSha = commitShaOptions.endSha,
                        changeLogPrinter = output.changeLogPrinter
                    )
                }
                tagOptions != null -> {
                    changeLogService.generateFromTags(
                        fromTag = tagOptions.fromTag,
                        toTag = tagOptions.toTag,
                        changeLogPrinter = output.changeLogPrinter
                    )
                }
                else -> {
                    changeLogService.generate(
                        changeLogPrinter = output.changeLogPrinter
                    )
                }
            }
        }
    }

    /**
     * Needed for optional parameters as the return the empty string instead of null
     * if set via ENV variables (as we do from our GitHub Actions)
     */
    private fun String?.valueOrNull() = if (this.isNullOrBlank()) null else this

    private companion object {
        // Published by Monta Reviews (reviews.vpn.monta.app/me), where people opt in.
        const val DEFAULT_RELEASE_SUBSCRIBERS_URL =
            "https://api.github.com/repos/monta-app/tool-reviews/contents/subscribers.json?ref=release-subscribers"
    }

    sealed class PrintingConfig(name: String) : OptionGroup(name) {
        abstract val changeLogPrinter: ChangeLogPrinter
    }

    class ConsolePrintingConfig : PrintingConfig("Options for printing to console") {
        override val changeLogPrinter: ChangeLogPrinter by lazy {
            ConsoleChangeLogPrinter()
        }
    }

    class CommitShaOptions : OptionGroup() {
        val startSha: String by option(
            help = "The github commit sha to start the change log from"
        ).required()
        val endSha: String by option(
            help = "The github commit sha to end the change log on"
        ).required()
    }

    class TagOptions : OptionGroup("Specify version range (both required together, or omit both for auto-detection)") {
        val fromTag: String by option(
            help = "The git tag to generate changelog from (e.g., v1.9.18)",
            names = arrayOf("--from-tag")
        ).required()
        val toTag: String by option(
            help = "The git tag to generate changelog to (e.g., v1.9.20)",
            names = arrayOf("--to-tag")
        ).required()
    }

    class SlackPrintingConfig : PrintingConfig("Options for printing to slack") {
        private val slackToken: String by option(
            help = "Slack token used for publishing",
            envvar = "CHANGELOG_SLACK_TOKEN"
        ).required()

        private val slackChannel: String? by option(
            help = "Slack channel ID (e.g., C02PDBL6GAU) or channel name (e.g., #my-channel) where the changelog will be published to. Channel IDs are recommended.",
            envvar = "CHANGELOG_SLACK_CHANNEL_NAME"
        )

        private val slackChannels: List<String>? by option(
            help = "Comma-separated list of Slack channel IDs (e.g., C02PDBL6GAU,C03ABCDEFGH) or channel names. Channel IDs are recommended.",
            envvar = "CHANGELOG_SLACK_CHANNELS"
        ).split(",")

        override val changeLogPrinter: ChangeLogPrinter by lazy {
            SlackChangeLogPrinter(
                slackToken = slackToken,
                slackChannels = buildSet {
                    slackChannel?.let {
                        if (it.isNotBlank()) {
                            add(it)
                        }
                    }
                    slackChannels?.let { list ->
                        val trimmed = list.filter {
                            it.isNotBlank()
                        }
                        addAll(trimmed)
                    }
                }
            )
        }
    }

    class SlackJsonPrintingConfig : PrintingConfig("Options for printing Slack JSON to stdout") {
        override val changeLogPrinter: ChangeLogPrinter by lazy {
            com.monta.changelog.printer.slack.SlackJsonPrinter()
        }
    }
}
