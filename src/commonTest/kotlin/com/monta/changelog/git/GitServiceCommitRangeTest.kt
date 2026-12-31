package com.monta.changelog.git

import com.monta.changelog.git.sorter.DateVerSorter
import com.monta.changelog.git.sorter.SemVerSorter
import com.monta.changelog.git.sorter.TagSorter
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class GitServiceCommitRangeTest :
    StringSpec({

        fun service(
            executor: FakeCommandExecutor,
            tagSorter: TagSorter = DateVerSorter(),
            tagPattern: String? = null,
        ) = GitService(
            tagSorter = tagSorter,
            tagPattern = tagPattern,
            pathExcludePattern = null,
            gitCommandUtil = GitCommandUtil(executor)
        )

        "getCommits reads the range between the two latest DateVer tags whatever order git lists them in" {
            val executor = FakeCommandExecutor(
                tags = listOf("2026-12-01-10-00", "2026-12-03-10-00", "not-a-date", "2026-12-02-10-00"),
                logs = mapOf("2026-12-03-10-00...2026-12-02-10-00" to gitLogEntry("aaa", "feat: newest"))
            )

            val info = service(executor).getCommits()

            info.tagName shouldBe "2026-12-03-10-00"
            info.previousTagName shouldBe "2026-12-02-10-00"
            info.commits.map { it.sha } shouldBe listOf("aaa")
        }

        "getCommits orders SemVer tags by version, not as text" {
            val executor = FakeCommandExecutor(
                tags = listOf("v1.2.0", "v1.10.0", "v1.9.3"),
                logs = mapOf("v1.10.0...v1.9.3" to gitLogEntry("aaa", "fix: patch"))
            )

            val info = service(executor, tagSorter = SemVerSorter()).getCommits()

            info.tagName shouldBe "v1.10.0"
            info.previousTagName shouldBe "v1.9.3"
        }

        "getCommits with one tag reads from HEAD back to that tag and has no previous tag" {
            val executor = FakeCommandExecutor(
                tags = listOf("2026-12-01-10-00"),
                headSha = "cafe",
                logs = mapOf("cafe...2026-12-01-10-00" to gitLogEntry("aaa", "feat: first release"))
            )

            val info = service(executor).getCommits()

            info.tagName shouldBe "2026-12-01-10-00"
            info.previousTagName.shouldBeNull()
            info.commits.map { it.sha } shouldBe listOf("aaa")
        }

        "getCommits without tags reads the whole history" {
            val executor = FakeCommandExecutor(
                tags = emptyList(),
                logs = mapOf("" to gitLogEntry("aaa", "feat: a") + gitLogEntry("bbb", "fix: b"))
            )

            val info = service(executor).getCommits()

            info.previousTagName.shouldBeNull()
            info.commits.map { it.sha } shouldBe listOf("aaa", "bbb")
        }

        "getCommits with a tag pattern only considers matching tags and sorts them by the captured group" {
            val executor = FakeCommandExecutor(
                tags = listOf("hub-2026-12-01-10-00", "api-2026-12-09-10-00", "hub-2026-12-02-10-00"),
                logs = mapOf("hub-2026-12-02-10-00...hub-2026-12-01-10-00" to gitLogEntry("aaa", "feat(hub): a"))
            )

            val info = service(executor, tagPattern = "hub-(.*)").getCommits()

            info.tagName shouldBe "hub-2026-12-02-10-00"
            info.previousTagName shouldBe "hub-2026-12-01-10-00"
        }

        "getCommitsBetweenTags strips the ref path from tag names" {
            val executor = FakeCommandExecutor(
                logs = mapOf("refs/tags/v2.0.0...refs/tags/v1.0.0" to gitLogEntry("aaa", "feat: a"))
            )

            val info = service(executor).getCommitsBetweenTags(fromTag = "refs/tags/v1.0.0", toTag = "refs/tags/v2.0.0")

            info.tagName shouldBe "v2.0.0"
            info.previousTagName shouldBe "v1.0.0"
        }

        "getCommits between shas reads that range and has no previous tag" {
            val executor = FakeCommandExecutor(logs = mapOf("start...end" to gitLogEntry("aaa", "feat: a")))

            val info = service(executor).getCommits(startSha = "start", endSha = "end")

            info.previousTagName.shouldBeNull()
            info.allCommitShas shouldBe listOf("aaa")
        }

        "merge commits are kept for PR discovery but left out of commits and non-conventional commits" {
            val executor = FakeCommandExecutor(
                logs = mapOf(
                    "to...from" to gitLogEntry("mmm", "Merge pull request #9 from monta-app/x", parents = "p1 p2") +
                        gitLogEntry("ccc", "Update README") +
                        gitLogEntry("aaa", "feat: a")
                )
            )

            val info = service(executor).getCommitsBetweenTags(fromTag = "from", toTag = "to")

            info.commits.map { it.sha } shouldBe listOf("aaa")
            info.nonConventionalCommits shouldBe listOf(NonConventionalCommit(sha = "ccc", subject = "Update README", author = "Ada"))
            info.allCommitShas shouldBe listOf("mmm", "ccc", "aaa")
        }

        "getRepoInfo reads owner and repository from SSH and HTTPS remotes" {
            service(FakeCommandExecutor(remoteUrl = "git@github.com:monta-app/server.git")).getRepoInfo() shouldBe
                RepoInfo(repoOwner = "monta-app", repoName = "server")
            service(FakeCommandExecutor(remoteUrl = "https://github.com/monta-app/server")).getRepoInfo() shouldBe
                RepoInfo(repoOwner = "monta-app", repoName = "server")
        }

        "getRepositoryUrl turns an SSH remote into the repository's web address" {
            service(FakeCommandExecutor(remoteUrl = "git@github.com:monta-app/server.git")).getRepositoryUrl() shouldBe
                "https://github.com/monta-app/server"
        }

        "getRepositoryUrl is null when the checkout has no origin remote" {
            val executor = FakeCommandExecutor(remoteUrl = null)

            service(executor).getRepositoryUrl().shouldBeNull()
            executor.commands shouldContain "git config --get remote.origin.url"
        }
    })
