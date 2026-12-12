// GitHub plugin internal / experimental APIs are used on purpose and only in this package
// (checked on every supported IDE line and by `./gradlew verifyPlugin`), so the IDE's "Unstable API Usage" warnings are suppressed here.
@file:Suppress("UnstableApiUsage")

package io.github.veyronsakai.githubmcptools.github

import com.intellij.collaboration.ui.toolwindow.ReviewTab
import com.intellij.collaboration.ui.toolwindow.ReviewToolwindowProjectViewModel
import com.intellij.collaboration.util.URIUtil
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.plugins.github.api.GHGQLRequests
import org.jetbrains.plugins.github.api.GHRepositoryCoordinates
import org.jetbrains.plugins.github.api.GithubApiRequestExecutor
import org.jetbrains.plugins.github.authentication.accounts.GHAccountManager
import org.jetbrains.plugins.github.authentication.accounts.GithubAccount
import org.jetbrains.plugins.github.authentication.accounts.GithubProjectDefaultAccountHolder
import org.jetbrains.plugins.github.exceptions.GithubAuthenticationException
import org.jetbrains.plugins.github.exceptions.GithubConfusingException
import org.jetbrains.plugins.github.pullrequest.data.GHPRIdentifier
import org.jetbrains.plugins.github.pullrequest.ui.GHPRConnectedProjectViewModel
import org.jetbrains.plugins.github.pullrequest.ui.GHPRConnectedProjectViewModelBase
import org.jetbrains.plugins.github.pullrequest.ui.GHPRProjectViewModel
import org.jetbrains.plugins.github.pullrequest.ui.toolwindow.GHPRToolWindowTab
import org.jetbrains.plugins.github.util.GHGitRepositoryMapping
import org.jetbrains.plugins.github.util.GHHostedRepositoriesManager
import java.io.IOException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A GitHub repository, e.g. `owner/repo` at `https://github.com/owner/repo`. */
internal data class GitHubRepositoryInfo(val fullName: String, val url: String) {
    /** GitHub names are case-insensitive, and the remote URL and the GitHub API can spell them differently. */
    fun isSameAs(other: GitHubRepositoryInfo?): Boolean =
        other != null && fullName.equals(other.fullName, ignoreCase = true) && url.equals(other.url, ignoreCase = true)

    companion object {
        fun of(coordinates: GHRepositoryCoordinates) =
            GitHubRepositoryInfo(coordinates.repositoryPath.toString(), coordinates.toUrl())
    }
}

/**
 * Access to the Pull Requests tool window of the bundled GitHub plugin.
 *
 * All GitHub plugin internal APIs (`@ApiStatus.Internal`) are used only in this package.
 * Every API used here was checked to exist with the same signature on branches 253 / 261 / 262 / 263.
 *
 * Git4Idea classes (`GitRepository`, `git4idea.remote.hosting.*`) are not referenced on purpose:
 * since 262 they live in the non-embedded module `intellij.vcs.git.backend`, which this plugin cannot see.
 */
internal class GitHubPullRequestsConnection private constructor(
    private val connected: GHPRConnectedProjectViewModel,
) {
    val repository: GitHubRepositoryInfo get() = GitHubRepositoryInfo.of(connected.repository)

    /** Login of the GitHub account used by the tool window. */
    val accountName: String get() = connected.listVm.account.name

    /**
     * Opens a view of the pull request and focuses it: its details tab in the tool window (which brings the tool window
     * to the front), or its timeline or diff editor tab.
     * Unlike `openPullRequestInfoAndTimeline(number)`, a missing PR is reported instead of silently ignored.
     * Also looks up the pull request on the current branch again (see [refreshPullRequestOnCurrentBranch]).
     * @return false if the repository has no pull request with this number
     */
    suspend fun openPullRequestView(number: Long, kind: PullRequestView.Kind): Boolean {
        val id = findPullRequestId(number) ?: return false
        withContext(Dispatchers.EDT) {
            when (kind) {
                PullRequestView.Kind.DETAILS -> connected.viewPullRequest(id, true)
                PullRequestView.Kind.TIMELINE -> connected.openPullRequestTimeline(id, true)
                PullRequestView.Kind.DIFF -> connected.openPullRequestDiff(id, true)
            }
            refreshPullRequestOnCurrentBranch()
        }
        return true
    }

    /**
     * Makes the GitHub plugin look up the pull request on the current branch again (one REST request per project,
     * run asynchronously), in this project and in the other open projects connected to the same repository.
     * The editor shows the changes of that pull request only, and the plugin looks it up only when the branch's upstream
     * changes, so a pull request created outside the IDE after `git push -u` (e.g. with `gh pr create`) is missed otherwise.
     *
     * The result is kept per project, and an MCP call acts on one project, so the other projects (e.g. another solution
     * of the same repository in the same IDE) would keep showing no changes. Only projects whose Pull Requests tool window
     * is already connected to the repository are looked up again; nothing is opened or connected in them.
     *
     * It is done on every call: whether the opened pull request is the one on the current branch is unknown here
     * (`prOnCurrentBranch` must not be read, and finding the current branch needs Git4Idea).
     * If the editor already shows the pull request's changes, they disappear for a moment while it is looked up,
     * the same as when the GitHub plugin reloads the list since 262.
     */
    private fun refreshPullRequestOnCurrentBranch() {
        val others = ProjectManager.getInstance().openProjects.mapNotNull { project ->
            if (project.isDisposed) return@mapNotNull null
            // Not created if the project never used the GitHub plugin. Reading `value` does not start the flow.
            project.serviceIfCreated<GHPRProjectViewModel>()?.connectedProjectVm?.value
        }.filter { it !== connected && it.repository == connected.repository }
        (listOf(connected) + others).forEach(::refreshPullRequestOnCurrentBranch)
    }

    /**
     * Closes pull request details tabs in the tool window, the same as clicking their close buttons.
     * @param number pull request number to limit to, or null for all pull requests
     * @return the closed tabs
     */
    suspend fun closePullRequestDetails(number: Long?): List<PullRequestView> {
        // The GitHub plugin's implementation (`GHPRToolWindowProjectViewModel`) holds the tabs of the tool window.
        val toolWindowVm = connected as? ReviewToolwindowProjectViewModel<*, *> ?: return emptyList()
        val fullName = repository.fullName
        return withContext(Dispatchers.EDT) { closeDetailsTabs(toolWindowVm, fullName, number) }
    }

    /** Shows the pull request list in the tool window, optionally reloading it from GitHub. */
    suspend fun viewList(refresh: Boolean) {
        withContext(Dispatchers.EDT) {
            if (refresh) connected.listVm.refresh()
            connected.viewList(true)
        }
    }

    /**
     * Number -> GraphQL node id, with one read-only GraphQL request using the tool window's account.
     * Found ids are cached, since opening several views of a pull request looks up the same number.
     * `GHPRDataContext.detailsService.findPRId` would do the same, but it is Kotlin `internal`.
     */
    private suspend fun findPullRequestId(number: Long): GHPRIdentifier? {
        val key = connected.repository to number
        pullRequestIds[key]?.let { return it }
        return requestPullRequestId(number)?.also { pullRequestIds[key] = it }
    }

    private suspend fun requestPullRequestId(number: Long): GHPRIdentifier? {
        val account = connected.listVm.account
        val token = service<GHAccountManager>().findCredentials(account)
            ?: throw GitHubAccessException(
                "The GitHub account '${account.name}' has no saved token.", authentication = true,
            )
        val executor = GithubApiRequestExecutor.Factory.getInstance().create(account.server, token)
        val request = GHGQLRequests.PullRequest.findOneId(connected.repository, number)
        return withContext(Dispatchers.IO) {
            try {
                // The indicator is cancelled together with the coroutine (e.g. when the MCP call is cancelled).
                coroutineToIndicator { indicator -> executor.execute(indicator, request) }
            }
            catch (e: GithubAuthenticationException) {
                throw GitHubAccessException("GitHub rejected the account '${account.name}': ${e.message}", authentication = true)
            }
            catch (e: GithubConfusingException) {
                // A missing PR is reported as a GraphQL error (type NOT_FOUND), and only the message is kept.
                if (e.message.orEmpty().contains("Could not resolve to a PullRequest", ignoreCase = true)) null
                else throw GitHubAccessException("GitHub API error: ${e.message}", authentication = false)
            }
            catch (e: IOException) {
                throw GitHubAccessException("GitHub API request failed: ${e.message}", authentication = false)
            }
        }
    }

    /** @property authentication true if the user must log in again */
    class GitHubAccessException(message: String, val authentication: Boolean) : Exception(message)

    /** Filter of the pull request list in the tool window. */
    val filter: PullRequestFilter
        get() = PullRequestFilter.of(connected.listVm.searchVm.searchState.value)

    /** Replaces the whole filter of the pull request list and shows the list; it reloads automatically. */
    suspend fun setFilter(filter: PullRequestFilter) {
        val value = filter.toSearchValue()
        withContext(Dispatchers.EDT) {
            connected.listVm.searchVm.searchState.value = value
            connected.viewList(true)
        }
    }

    sealed interface Result {
        class Connected(val connection: GitHubPullRequestsConnection) : Result

        /** The project has no Git remote pointing to a known GitHub server. */
        data object NoGitHubRepository : Result

        /** The requested repository is not one of the project's GitHub repositories. */
        class RepositoryNotFound(val requested: String, val known: List<GitHubRepositoryInfo>) : Result

        /** No GitHub account is registered in the IDE for the repository's server. */
        class NotLoggedIn(val repository: GitHubRepositoryInfo) : Result

        /** Several accounts exist for the server and none is selected or set as the project default. */
        class AmbiguousAccount(val repository: GitHubRepositoryInfo, val accounts: List<String>) : Result

        /** The account exists but its token is missing; the user must log in again. */
        class MissingCredentials(val repository: GitHubRepositoryInfo, val account: String) : Result

        /** The tool window did not connect in time (not logged in, repository not chosen, or a connection error). */
        class NotConnected(val requested: GitHubRepositoryInfo?) : Result
    }

    class Status(
        /** GitHub repositories found in the project's Git remotes. */
        val repositories: List<GitHubRepositoryInfo>,
        /** Repository the Pull Requests tool window is connected to, or null. */
        val connected: GitHubRepositoryInfo?,
        /** Login of the GitHub account used for the connection, or null. */
        val account: String?,
    )

    companion object {
        private val LOG = logger<GitHubPullRequestsConnection>()

        /**
         * `GHPRConnectedProjectViewModelBase.refreshPrOnCurrentBranch()`, or null if it cannot be called.
         * It is `protected final` with the same signature on 253 / 261 / 262 / 263 (the GitHub plugin calls it after
         * creating a pull request in the IDE), and 253 and 261 have no public way to do the same, so it is called by reflection.
         * `verifyPlugin` does not check reflection: if this fails (e.g. it is renamed in a later IDE),
         * [refreshPullRequestOnCurrentBranch] falls back to reloading the list.
         */
        private val refreshPrOnCurrentBranchMethod: Method? by lazy {
            try {
                val method = GHPRConnectedProjectViewModelBase::class.java.getDeclaredMethod("refreshPrOnCurrentBranch")
                if (method.trySetAccessible()) method
                else null.also { LOG.warn("refreshPrOnCurrentBranch is not accessible") }
            }
            catch (e: NoSuchMethodException) {
                null.also { LOG.warn("refreshPrOnCurrentBranch was not found", e) }
            }
            catch (e: SecurityException) {
                null.also { LOG.warn("refreshPrOnCurrentBranch is not accessible", e) }
            }
        }

        /** Makes the GitHub plugin look up the pull request on the current branch of [projectVm]'s project again. */
        private fun refreshPullRequestOnCurrentBranch(projectVm: GHPRConnectedProjectViewModel) {
            val method = refreshPrOnCurrentBranchMethod
            if (method != null && projectVm is GHPRConnectedProjectViewModelBase) {
                try {
                    method.invoke(projectVm)
                    return
                }
                catch (e: ReflectiveOperationException) {
                    LOG.warn("Could not look up the pull request on the current branch; reloading the list instead", e)
                }
            }
            // Since 262, reloading the list also looks up the pull request on the current branch (253 and 261 do not).
            projectVm.listVm.refresh()
        }

        private val CONNECT_TIMEOUT: Duration = 15.seconds
        private val STATUS_TIMEOUT: Duration = 500.milliseconds

        /** How long to keep waiting for a repository that is not in the (possibly still loading) list yet. */
        private val REPOSITORY_DISCOVERY_TIMEOUT: Duration = 3.seconds

        /**
         * Pull request ids by repository and number. A pull request's id never changes,
         * and only pull requests opened through the tools are added, so entries are never removed.
         * (`GHRepositoryCoordinates` equality and hash code both ignore the case of owner/repo and the server's scheme.)
         */
        private val pullRequestIds = ConcurrentHashMap<Pair<GHRepositoryCoordinates, Long>, GHPRIdentifier>()

        /** The current connection, without opening the tool window or changing anything. Null if not connected. */
        suspend fun current(project: Project): GitHubPullRequestsConnection? =
            awaitConnected(project.service<GHPRProjectViewModel>(), STATUS_TIMEOUT)?.let(::GitHubPullRequestsConnection)

        /** Reads the state without opening the tool window or changing anything. */
        suspend fun status(project: Project): Status {
            val connected = current(project)
            // Not `selectorVm`: creating it starts the GitHub plugin's auto-connection, and this must not change anything.
            val repositories = project.service<GHHostedRepositoriesManager>().knownRepositoriesState.value
            return Status(
                repositories = repositories.map { GitHubRepositoryInfo.of(it.repository) }.sortedBy { it.fullName },
                connected = connected?.repository,
                account = connected?.accountName,
            )
        }

        /**
         * Shows the Pull Requests tool window (see [showToolWindow]) and waits until it is connected.
         *
         * @param repository `owner/repo` or a repository URL. If null, keeps the current repository
         * (or whatever the GitHub plugin selects automatically). If it differs from the current one,
         * the tool window is switched to it, the same as choosing it in the tool window's selector.
         * The tool window is shown only after the arguments are checked, so a failing call does not steal the focus.
         * @param showToolWindow if false and the tool window is already connected to the repository, it is not shown
         * (e.g. to open only an editor tab). It is still shown when it has to connect or switch the repository first.
         *
         * `activateAndAwaitProject` is intentionally not used: its signature changed in 263 (binary incompatible).
         */
        suspend fun connect(project: Project, repository: String? = null, showToolWindow: Boolean = true): Result {
            val projectVm = project.service<GHPRProjectViewModel>()

            if (repository == null) {
                if (!showToolWindow) {
                    awaitConnected(projectVm, STATUS_TIMEOUT)?.let { return Result.Connected(GitHubPullRequestsConnection(it)) }
                }
                projectVm.activate()
                val connected = awaitConnected(projectVm, CONNECT_TIMEOUT)
                return when {
                    connected != null -> Result.Connected(GitHubPullRequestsConnection(connected))
                    !projectVm.isAvailable.value -> Result.NoGitHubRepository
                    else -> Result.NotConnected(null)
                }
            }

            val (known, target) = awaitRepository(project, repository)
            if (known.isEmpty()) return Result.NoGitHubRepository
            if (target == null) {
                return Result.RepositoryNotFound(repository, known.map { GitHubRepositoryInfo.of(it.repository) }.sortedBy { it.fullName })
            }
            val targetInfo = GitHubRepositoryInfo.of(target.repository)

            // GHRepositoryCoordinates equality ignores the case of owner/repo.
            val current = awaitConnected(projectVm, STATUS_TIMEOUT)
            if (current != null && current.repository == target.repository) {
                if (showToolWindow) projectVm.activate()
                return Result.Connected(GitHubPullRequestsConnection(current))
            }

            val accounts = service<GHAccountManager>().accountsState.value
                .filter { URIUtil.equalWithoutSchema(it.server.toURI(), target.repository.serverPath.toURI()) }
            if (accounts.isEmpty()) return Result.NotLoggedIn(targetInfo)
            val selector = projectVm.selectorVm
            // 1. the account already selected in the tool window (used for the current connection)
            // 2. the project's default GitHub account (Settings | Version Control | GitHub)
            // 3. the only account for the server
            val account: GithubAccount = selector.accountSelectionState.value?.takeIf { it in accounts }
                ?: project.service<GithubProjectDefaultAccountHolder>().account?.takeIf { it in accounts }
                ?: accounts.singleOrNull()
                ?: return Result.AmbiguousAccount(targetInfo, accounts.map { it.name }.sorted())
            // Asked directly: the selector's `missingCredentialsState` is updated asynchronously and can be stale.
            if (service<GHAccountManager>().findCredentials(account) == null) {
                return Result.MissingCredentials(targetInfo, account.name)
            }

            projectVm.activate()
            // Select and submit in one EDT task, so the GitHub plugin's own auto-connection cannot change the selection in between.
            withContext(Dispatchers.EDT) {
                selector.repoSelectionState.value = target
                selector.accountSelectionState.value = account
                selector.submitSelection()
            }
            val connected = awaitConnected(projectVm, CONNECT_TIMEOUT) { it.repository == target.repository }
            return if (connected != null) Result.Connected(GitHubPullRequestsConnection(connected))
            else Result.NotConnected(targetInfo)
        }

        /** Waits up to [timeout] for a connected tool window matching [predicate]. null on timeout. */
        private suspend fun awaitConnected(
            projectVm: GHPRProjectViewModel,
            timeout: Duration,
            predicate: (GHPRConnectedProjectViewModel) -> Boolean = { true },
        ): GHPRConnectedProjectViewModel? =
            withTimeoutOrNull(timeout) {
                // connectedProjectVm starts lazily, so its first value can be null even when connected.
                projectVm.connectedProjectVm.filterNotNull().first(predicate)
            }

        /**
         * Returns the project's GitHub repositories and the one matching [requested] (null if none).
         * Right after the IDE starts, Git remotes are still loading: waits until the list is not empty,
         * then a little longer for [requested], since more remotes (e.g. GitHub Enterprise ones) can appear later.
         */
        private suspend fun awaitRepository(
            project: Project,
            requested: String,
        ): Pair<Set<GHGitRepositoryMapping>, GHGitRepositoryMapping?> {
            val state = project.service<GHHostedRepositoriesManager>().knownRepositoriesState
            val known = withTimeoutOrNull(CONNECT_TIMEOUT) { state.first { it.isNotEmpty() } }
                ?: return emptySet<GHGitRepositoryMapping>() to null
            findRepository(known, requested)?.let { return known to it }
            val later = withTimeoutOrNull(REPOSITORY_DISCOVERY_TIMEOUT) {
                state.first { repos -> findRepository(repos, requested) != null }
            } ?: state.value
            return later to findRepository(later, requested)
        }

        /**
         * Finds [requested] (`owner/repo` or a URL) among [known] repositories, ignoring case.
         * Falls back to looking for `owner/repo` anywhere in the path, for URLs that [normalizeRepositoryName]
         * cannot split (e.g. GitHub Enterprise with a path prefix: `https://ghe.example.com/github/owner/repo`).
         */
        private fun findRepository(known: Collection<GHGitRepositoryMapping>, requested: String): GHGitRepositoryMapping? {
            val fullName = normalizeRepositoryName(requested)
            known.firstOrNull { it.repository.repositoryPath.toString().equals(fullName, ignoreCase = true) }?.let { return it }
            val path = "/" + stripQueryAndFragment(requested).removeSuffix("/").removeSuffix(".git").lowercase() + "/"
            return known.firstOrNull { path.contains("/" + it.repository.repositoryPath.toString().lowercase() + "/") }
        }

        /**
         * Returns `owner/repo` from `owner/repo`, a repository or pull request URL
         * (`https://host/owner/repo(.git)`, `https://host/owner/repo/pull/12?tab=files#x`, `host/owner/repo`)
         * or an SSH remote (`git@host:owner/repo.git`).
         */
        internal fun normalizeRepositoryName(value: String): String {
            val trimmed = stripQueryAndFragment(value.trim())
            val path = when {
                "://" in trimmed -> trimmed.substringAfter("://").substringAfter('/', "")  // drop scheme and host
                Regex("^[^/]+@[^/:]+:").containsMatchIn(trimmed) -> trimmed.substringAfter(':')  // git@host:owner/repo
                else -> trimmed
            }
            // GitHub owner names cannot contain '.' or ':', so such a first segment is a host (github.com/..., localhost:8080/...).
            val segments = path.split('/').filter { it.isNotEmpty() }.let { s ->
                if (s.size > 2 && (s.first().contains('.') || s.first().contains(':'))) s.drop(1) else s
            }
            if (segments.size < 2) return trimmed
            return "${segments[0]}/${segments[1].removeSuffix(".git")}"
        }

        private fun stripQueryAndFragment(value: String): String = value.substringBefore('#').substringBefore('?')

        /**
         * Closes the pull request details tabs of [toolWindowVm] (call on the EDT, like the tabs' close buttons do).
         * The "new pull request" tab is kept: it is a form that may hold the user's input.
         * @param repository `owner/repo` of the connection, for the result
         * @param number pull request number to limit to, or null for all pull requests
         * @return the closed tabs
         */
        internal fun <T : ReviewTab> closeDetailsTabs(
            toolWindowVm: ReviewToolwindowProjectViewModel<T, *>,
            repository: String,
            number: Long?,
        ): List<PullRequestView> {
            val toClose = toolWindowVm.tabs.value.tabs.mapNotNull { (tab, tabVm) ->
                val pullRequest = (tab as? GHPRToolWindowTab.PullRequest)?.prId ?: return@mapNotNull null
                if (number != null && pullRequest.number != number) return@mapNotNull null
                tab to PullRequestView(repository, pullRequest.number, PullRequestView.Kind.DETAILS, tabVm.displayName)
            }
            toClose.forEach { (tab, _) -> toolWindowVm.closeTab(tab) }
            return toClose.map { it.second }
        }
    }
}
