package com.monta.changelog.log

import com.monta.changelog.git.FakeCommandExecutor
import com.monta.changelog.git.gitLogEntry
import com.monta.changelog.git.sorter.DateVerSorter
import com.monta.changelog.jira.AdfNode
import com.monta.changelog.model.ChangeLog
import com.monta.changelog.model.Commit
import com.monta.changelog.model.ConventionalCommitType
import com.monta.changelog.printer.ChangeLogPrinter
import com.monta.changelog.util.LinkResolver
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

private class RecordingPrinter(
    private val result: ChangeLogPrinter.PrintResult? = null,
) : ChangeLogPrinter {
    val printed = mutableListOf<ChangeLog>()

    override suspend fun print(linkResolvers: List<LinkResolver>, changeLog: ChangeLog): ChangeLogPrinter.PrintResult? {
        printed += changeLog
        return result
    }
}

private fun service(
    executor: FakeCommandExecutor = FakeCommandExecutor(),
    stage: String? = null,
    triggeredBy: String? = null,
    commentOnPrs: Boolean = false,
    commentOnJira: Boolean = false,
    jiraEmail: String? = null,
    jiraToken: String? = null,
) = ChangeLogService(
    debug = false,
    serviceName = "Changelog CLI",
    jiraAppName = "montaapp",
    jiraEmail = jiraEmail,
    jiraToken = jiraToken,
    tagSorter = DateVerSorter(),
    githubRelease = false,
    githubToken = null,
    tagPattern = null,
    pathExcludePattern = null,
    jobUrl = null,
    triggeredBy = triggeredBy,
    dockerImage = null,
    imageTag = null,
    previousImageTag = null,
    stage = stage,
    deploymentStartTime = null,
    deploymentEndTime = null,
    deploymentUrl = null,
    commentOnPrs = commentOnPrs,
    commentOnJira = commentOnJira,
    commandExecutor = executor
)

private fun executorWith(vararg entries: List<String>) = FakeCommandExecutor(
    logs = mapOf("v2...v1" to entries.toList().flatten())
)

private suspend fun ChangeLogService.printed(): ChangeLog {
    val printer = RecordingPrinter()
    generateFromTags(changeLogPrinter = printer, fromTag = "v1", toTag = "v2")
    return printer.printed.single()
}

private fun commit(type: ConventionalCommitType, message: String, scope: String? = null) = Commit(
    type = type,
    scope = scope,
    breaking = false,
    message = message
)

private fun changeLog(
    stage: String? = "production",
    dockerImage: String? = null,
    deploymentStartTime: String? = null,
    deploymentEndTime: String? = null,
) = ChangeLog(
    serviceName = "Changelog CLI",
    jiraAppName = "montaapp",
    tagName = "v2",
    previousTagName = "v1",
    repoOwner = "monta-app",
    repoName = "changelog-cli",
    repositoryUrl = "https://github.com/monta-app/changelog-cli",
    groupedCommitMap = mapOf(
        "Hub API" to mapOf(ConventionalCommitType.Feature to listOf(commit(ConventionalCommitType.Feature, "add export (#12)")))
    ),
    pullRequests = listOf("12"),
    jiraTickets = listOf("CHG-1"),
    stage = stage,
    dockerImage = dockerImage,
    deploymentStartTime = deploymentStartTime,
    deploymentEndTime = deploymentEndTime
)

private val slackPosted = ChangeLogPrinter.PrintResult(slackMessageUrl = "https://monta.slack.com/archives/C1/p1")

private val linkResolvers = listOf(
    LinkResolver.Jira(jiraAppName = "montaapp"),
    LinkResolver.Github(repoOwner = "monta-app", repoName = "changelog-cli")
)

private fun AdfNode.flatText(): String = (text ?: "") + (content?.joinToString("") { it.flatText() } ?: "")

class ChangeLogServiceTest :
    StringSpec({

        "the printed changelog carries the tag range and the repository read from the remote" {
            val changeLog = service(executorWith(gitLogEntry("aaa", "feat: a")), stage = "production").printed()

            changeLog.tagName shouldBe "v2"
            changeLog.previousTagName shouldBe "v1"
            changeLog.repoOwner shouldBe "monta-app"
            changeLog.repoName shouldBe "changelog-cli"
            changeLog.repositoryUrl shouldBe "https://github.com/monta-app/changelog-cli"
            changeLog.stage shouldBe "production"
        }

        "commits are grouped by readable scope with unscoped commits first and types in their sort order" {
            val changeLog = service(
                executorWith(
                    gitLogEntry("a", "fix(hub-api): b"),
                    gitLogEntry("b", "feat(hub-api): a"),
                    gitLogEntry("c", "chore: c"),
                    gitLogEntry("d", "feat: d")
                )
            ).printed()

            val grouped = changeLog.groupedCommitMap
            grouped.keys.toList() shouldBe listOf(null, "Hub API")
            grouped.getValue(null).keys.toList() shouldBe listOf(ConventionalCommitType.Feature, ConventionalCommitType.Chore)
            grouped.getValue("Hub API").keys.toList() shouldBe listOf(ConventionalCommitType.Feature, ConventionalCommitType.Fix)
            grouped.getValue("Hub API").getValue(ConventionalCommitType.Fix).map { it.message } shouldBe listOf("b")
        }

        "without a GitHub token pull requests come from commit messages, deduplicated and in numeric order" {
            val changeLog = service(
                executorWith(
                    gitLogEntry("a", "feat: a (#12)"),
                    gitLogEntry("b", "fix: b (#3)"),
                    gitLogEntry("c", "chore: c, follow-up to #12")
                )
            ).printed()

            changeLog.pullRequests shouldBe listOf("3", "12")
        }

        "without a GitHub token a merge commit's pull request is not found" {
            val changeLog = service(
                executorWith(
                    gitLogEntry("m", "Merge pull request #99 from monta-app/x", parents = "p1 p2"),
                    gitLogEntry("a", "feat: a")
                )
            ).printed()

            changeLog.pullRequests shouldNotContain "99"
        }

        "Jira tickets come from subjects, bodies and Atlassian links, deduplicated and sorted" {
            val changeLog = service(
                executorWith(
                    gitLogEntry("a", "feat: CHG-2 add export", body = "feat: CHG-2 add export\n\nSee https://montaapp.atlassian.net/browse/OPS-7"),
                    gitLogEntry("b", "fix: ABC-1 fix it"),
                    gitLogEntry("c", "chore: CHG-2 tidy")
                )
            ).printed()

            changeLog.jiraTickets shouldBe listOf("ABC-1", "CHG-2", "OPS-7")
        }

        "a bot that triggered the release stays the actor when no GitHub token can find the person" {
            val changeLog = service(executorWith(gitLogEntry("a", "feat: a (#5)")), triggeredBy = "monta-zipper[bot]").printed()

            changeLog.triggeredBy shouldBe "monta-zipper[bot]"
            changeLog.triggeredByName.shouldBeNull()
        }

        "generateFromShas reads the commits between the two shas without a previous tag" {
            val printer = RecordingPrinter()
            service(FakeCommandExecutor(logs = mapOf("start...end" to gitLogEntry("a", "feat: a")))).generateFromShas(
                changeLogPrinter = printer,
                startSha = "start",
                endSha = "end"
            )

            val changeLog = printer.printed.single()
            changeLog.previousTagName.shouldBeNull()
            changeLog.groupedCommitMap.getValue(null).getValue(ConventionalCommitType.Feature).map { it.sha } shouldBe listOf("a")
        }

        "pull requests are commented on only when the flag is on" {
            service(commentOnPrs = false).shouldCommentOnPRs(changeLog(), slackPosted) shouldBe false
            service(commentOnPrs = true).shouldCommentOnPRs(changeLog(), slackPosted) shouldBe true
        }

        "pull requests are commented on for production and internal releases in any case, never staging" {
            val service = service(commentOnPrs = true)

            service.shouldCommentOnPRs(changeLog(stage = "Production"), slackPosted) shouldBe true
            service.shouldCommentOnPRs(changeLog(stage = "INTERNAL"), slackPosted) shouldBe true
            service.shouldCommentOnPRs(changeLog(stage = "staging"), slackPosted) shouldBe false
            service.shouldCommentOnPRs(changeLog(stage = null), slackPosted) shouldBe false
        }

        "pull requests are not commented on until the changelog was posted to Slack" {
            val service = service(commentOnPrs = true)

            service.shouldCommentOnPRs(changeLog(), null) shouldBe false
            service.shouldCommentOnPRs(changeLog(), ChangeLogPrinter.PrintResult()) shouldBe false
        }

        "Jira tickets are not commented on without Jira credentials" {
            service(commentOnJira = true).shouldCommentOnJira(changeLog(), slackPosted) shouldBe false
        }

        "Jira tickets are commented on for a production release posted to Slack once credentials are set" {
            val service = service(commentOnJira = true, jiraEmail = "bot@example.com", jiraToken = "token")

            service.shouldCommentOnJira(changeLog(), slackPosted) shouldBe true
            service.shouldCommentOnJira(changeLog(stage = "staging"), slackPosted) shouldBe false
            service.shouldCommentOnJira(changeLog(), null) shouldBe false
            service(commentOnJira = false, jiraEmail = "bot@example.com", jiraToken = "token")
                .shouldCommentOnJira(changeLog(), slackPosted) shouldBe false
        }

        "the PR comment of a finished deployment says deployed and links the changeset and Slack post" {
            val comment = service().buildPRComment(
                changeLog = changeLog(deploymentStartTime = "2026-12-01T10:00:00Z", deploymentEndTime = "2026-12-01T10:04:32Z"),
                printResult = slackPosted,
                linkResolvers = linkResolvers
            )

            comment shouldContain "## 🚀 Production Deployment"
            comment shouldContain "This PR was deployed to production - release **v2**"
            comment shouldContain "**Hub API**"
            comment shouldContain "- add export ([#12](https://redirect.github.com/monta-app/changelog-cli/pull/12))"
            comment shouldContain "*Deployed to **Production**"
            comment shouldContain "(4m 32s)"
            comment shouldContain "[Changeset](https://github.com/monta-app/changelog-cli/compare/v1...v2)"
            comment shouldContain "[Slack](https://monta.slack.com/archives/C1/p1)"
        }

        "the PR comment of a service without deployment times says deployment pending" {
            val comment = service().buildPRComment(
                changeLog = changeLog(dockerImage = "changelog-cli"),
                printResult = slackPosted,
                linkResolvers = linkResolvers
            )

            comment shouldContain "## 🚀 Production Release (Deployment Pending)"
            comment shouldContain "This PR was included in a production release and is awaiting deployment"
            comment shouldContain "*Released to **Production** • ⏳ Deployment pending*"
        }

        "the PR comment of a library release says released without a pending deployment" {
            val comment = service().buildPRComment(
                changeLog = changeLog(),
                printResult = slackPosted,
                linkResolvers = linkResolvers
            )

            comment shouldContain "*Released to **Production***"
            comment shouldNotContain "Deployment pending"
        }

        "the Jira comment names the service and drops the PR comment's bold footer" {
            val document = service().buildJiraComment(
                changeLog = changeLog(deploymentStartTime = "2026-12-01T10:00:00Z", deploymentEndTime = "2026-12-01T10:04:32Z"),
                printResult = slackPosted,
                linkResolvers = linkResolvers
            )

            val text = document.content.joinToString("\n") { it.flatText() }
            text shouldContain "This ticket was deployed to production - Changelog CLI v2"
            text shouldContain "Deployed to Production"
            text shouldNotContain "**"
        }
    })
