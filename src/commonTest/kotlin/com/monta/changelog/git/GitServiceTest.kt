package com.monta.changelog.git

import com.monta.changelog.git.sorter.DateVerSorter
import com.monta.changelog.git.sorter.SemVerSorter
import com.monta.changelog.git.sorter.TagSorter
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class GitServiceTest :
    StringSpec({

        fun log(sha: String) = LogItem(
            author = Author(date = "2026-08-25", email = "a@b.c", name = "A"),
            committer = Author(date = "2026-08-25", email = "a@b.c", name = "A"),
            commit = sha,
            subject = "feat: $sha #1",
            body = "feat: $sha #1",
            parents = "p0"
        )

        fun service(fake: GitCommandUtil, pathExcludePattern: String?) = GitService(
            tagSorter = DateVerSorter(),
            tagPattern = null,
            pathExcludePattern = pathExcludePattern,
            gitCommandUtil = fake
        )

        // allCommitShas feeds PR discovery. A commit whose files are all excluded
        // must not reach it, or its PR gets commented on for a change that isn't
        // in this changelog.
        "allCommitShas excludes commits whose files all match the path-exclude pattern" {
            val fake = object : GitCommandUtil() {
                override fun getLogs(latestTag: String, previousTag: String) = listOf(log("aaa"), log("bbb"))
                override fun getFilesInCommit(commitId: String) = when (commitId) {
                    "aaa" -> listOf("apps/hub/x.ts")
                    else -> listOf("apps/other/y.ts")
                }
            }
            val info = service(fake, pathExcludePattern = "^apps/other/").getCommitsBetweenTags(fromTag = "from", toTag = "to")
            info.allCommitShas shouldBe listOf("aaa")
        }

        "allCommitShas keeps every commit when no path-exclude pattern is set" {
            val fake = object : GitCommandUtil() {
                override fun getLogs(latestTag: String, previousTag: String) = listOf(log("aaa"), log("bbb"))
            }
            val info = service(fake, pathExcludePattern = null).getCommitsBetweenTags(fromTag = "from", toTag = "to")
            info.allCommitShas shouldBe listOf("aaa", "bbb")
        }

        fun gitService(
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

            val info = gitService(executor).getCommits()

            info.tagName shouldBe "2026-12-03-10-00"
            info.previousTagName shouldBe "2026-12-02-10-00"
            info.commits.map { it.sha } shouldBe listOf("aaa")
        }

        "getCommits orders SemVer tags by version, not as text" {
            val executor = FakeCommandExecutor(
                tags = listOf("v1.2.0", "v1.10.0", "v1.9.3"),
                logs = mapOf("v1.10.0...v1.9.3" to gitLogEntry("aaa", "fix: patch"))
            )

            val info = gitService(executor, tagSorter = SemVerSorter()).getCommits()

            info.tagName shouldBe "v1.10.0"
            info.previousTagName shouldBe "v1.9.3"
        }

        "getCommits with one tag reads from HEAD back to that tag and has no previous tag" {
            val executor = FakeCommandExecutor(
                tags = listOf("2026-12-01-10-00"),
                headSha = "cafe",
                logs = mapOf("cafe...2026-12-01-10-00" to gitLogEntry("aaa", "feat: first release"))
            )

            val info = gitService(executor).getCommits()

            info.tagName shouldBe "2026-12-01-10-00"
            info.previousTagName.shouldBeNull()
            info.commits.map { it.sha } shouldBe listOf("aaa")
        }

        "getCommits without tags reads the whole history" {
            val executor = FakeCommandExecutor(
                tags = emptyList(),
                logs = mapOf("" to gitLogEntry("aaa", "feat: a") + gitLogEntry("bbb", "fix: b"))
            )

            val info = gitService(executor).getCommits()

            info.previousTagName.shouldBeNull()
            info.commits.map { it.sha } shouldBe listOf("aaa", "bbb")
        }

        "getCommits with a tag pattern only considers matching tags and sorts them by the captured group" {
            val executor = FakeCommandExecutor(
                tags = listOf("hub-2026-12-01-10-00", "api-2026-12-09-10-00", "hub-2026-12-02-10-00"),
                logs = mapOf("hub-2026-12-02-10-00...hub-2026-12-01-10-00" to gitLogEntry("aaa", "feat(hub): a"))
            )

            val info = gitService(executor, tagPattern = "hub-(.*)").getCommits()

            info.tagName shouldBe "hub-2026-12-02-10-00"
            info.previousTagName shouldBe "hub-2026-12-01-10-00"
        }

        "getCommitsBetweenTags strips the ref path from tag names" {
            val executor = FakeCommandExecutor(
                logs = mapOf("refs/tags/v2.0.0...refs/tags/v1.0.0" to gitLogEntry("aaa", "feat: a"))
            )

            val info = gitService(executor).getCommitsBetweenTags(fromTag = "refs/tags/v1.0.0", toTag = "refs/tags/v2.0.0")

            info.tagName shouldBe "v2.0.0"
            info.previousTagName shouldBe "v1.0.0"
        }

        "getCommits between shas reads that range and has no previous tag" {
            val executor = FakeCommandExecutor(logs = mapOf("start...end" to gitLogEntry("aaa", "feat: a")))

            val info = gitService(executor).getCommits(startSha = "start", endSha = "end")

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

            val info = gitService(executor).getCommitsBetweenTags(fromTag = "from", toTag = "to")

            info.commits.map { it.sha } shouldBe listOf("aaa")
            info.nonConventionalCommits shouldBe listOf(NonConventionalCommit(sha = "ccc", subject = "Update README", author = "Ada"))
            info.allCommitShas shouldBe listOf("mmm", "ccc", "aaa")
        }

        "getRepoInfo reads owner and repository from SSH and HTTPS remotes" {
            gitService(FakeCommandExecutor(remoteUrl = "git@github.com:monta-app/server.git")).getRepoInfo() shouldBe
                RepoInfo(repoOwner = "monta-app", repoName = "server")
            gitService(FakeCommandExecutor(remoteUrl = "https://github.com/monta-app/server")).getRepoInfo() shouldBe
                RepoInfo(repoOwner = "monta-app", repoName = "server")
        }

        "getRepositoryUrl turns an SSH remote into the repository's web address" {
            gitService(FakeCommandExecutor(remoteUrl = "git@github.com:monta-app/server.git")).getRepositoryUrl() shouldBe
                "https://github.com/monta-app/server"
        }

        "getRepositoryUrl is null when the checkout has no origin remote" {
            gitService(FakeCommandExecutor(remoteUrl = null)).getRepositoryUrl().shouldBeNull()
        }
    })
