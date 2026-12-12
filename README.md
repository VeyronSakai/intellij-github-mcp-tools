# GitHub MCP Tools

![Build](https://github.com/VeyronSakai/intellij-github-mcp-tools/workflows/Build/badge.svg)
[![Version](https://img.shields.io/jetbrains/plugin/v/35734.svg)](https://plugins.jetbrains.com/plugin/35734-github-mcp-tools)

<!-- Plugin description -->
An IntelliJ Platform plugin (IntelliJ IDEA, Rider, PyCharm, ...) that adds GitHub tools to the IDE's built-in MCP server.
MCP clients such as Claude Code can use them to open pull requests in the IDE's Pull Requests tool window.

The tools only open and show things in the IDE. They never modify data on GitHub
(use the official GitHub MCP server for that).
<!-- Plugin description end -->

This is an independent plugin and is not affiliated with or endorsed by GitHub or JetBrains.

## Installation

- From [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/35734-github-mcp-tools):
  <kbd>Settings</kbd> > <kbd>Plugins</kbd> > <kbd>Marketplace</kbd> > search for "GitHub MCP Tools" > <kbd>Install</kbd>
- Manually: download `intellij-github-mcp-tools-<version>-signed.zip` from the [latest release](https://github.com/VeyronSakai/intellij-github-mcp-tools/releases/latest),
  then <kbd>Settings</kbd> > <kbd>Plugins</kbd> > <kbd>⚙️</kbd> > <kbd>Install Plugin from Disk...</kbd>

## Usage

1. Enable the IDE's MCP server: <kbd>Settings</kbd> > <kbd>Tools</kbd> > <kbd>MCP Server</kbd>.
2. Connect your MCP client (e.g. Claude Code) to it; the same settings page shows how.
3. Open a project with a GitHub remote, and log in to GitHub in the IDE (<kbd>Settings</kbd> > <kbd>Version Control</kbd> > <kbd>GitHub</kbd>).
4. Ask the client, for example: "Open pull request #123 in the IDE".

## Tools

| Tool | Description |
| --- | --- |
| `github_list_repositories` | Lists the project's GitHub repositories, the one selected in the Pull Requests tool window, and the GitHub account. Read-only. |
| `github_select_repository` | Selects the repository of the Pull Requests tool window and shows its pull request list. Parameter: `repository` (`owner/repo`). |
| `github_open_pull_request_details` | Shows a pull request's details (description, status, commits, changed files) in the tool window. Parameters: `number`, `repository` (optional). |
| `github_open_pull_request_timeline` | Shows a pull request's timeline (description, comments, reviews) in an editor tab. Parameters: `number`, `repository` (optional). |
| `github_open_pull_request_diff` | Shows a pull request's changes (diff) in an editor tab. Parameters: `number`, `repository` (optional). |
| `github_open_pull_request_list` | Shows the pull request list. Parameters: `refresh` (reload from GitHub, default false), `repository` (optional). |
| `github_close_pull_request_details` | Closes pull request details tabs in the tool window. Parameters (all optional): `number` (all pull requests if omitted), `repository`. |
| `github_close_pull_request_timeline` | Closes pull request timeline editor tabs. Parameters (all optional): `number` (all pull requests if omitted), `repository`. |
| `github_close_pull_request_diff` | Closes pull request diff editor tabs. Parameters (all optional): `number` (all pull requests if omitted), `repository`. |
| `github_close_tool_window` | Hides the Pull Requests tool window. Its tabs are kept. |
| `github_get_pull_request_filter` | Returns the filter of the pull request list. Read-only. |
| `github_set_pull_request_filter` | Replaces the filter of the pull request list. Parameters (all optional): `query`, `state`, `author`, `assignee`, `label`, `reviewState`, `sort`, `repository`. |

When `repository` is given and differs from the selected one, the tool window is switched to it first.

The `github_open_pull_request_*` tools also make the IDE look up the pull request on the checked-out branch again,
so the editor shows its changes even when it was created outside the IDE after the branch was pushed (e.g. with `gh pr create`).
This is also done in the other open projects (e.g. another solution of the same repository) whose Pull Requests tool window
is connected to the same repository.

## Requirements

- IntelliJ Platform IDE 2025.3 (build 253) or later, e.g. IntelliJ IDEA or Rider
- Bundled plugins enabled: GitHub, MCP Server
- The project has a GitHub remote, and you are logged in to GitHub in the IDE

## Development

```shell
./gradlew buildPlugin   # build the plugin zip into build/distributions
./gradlew runLocalIde   # run an IDE installed on your machine with the plugin (see below)
./gradlew runIde        # download and run IntelliJ IDEA (the oldest supported version) with the plugin
```

`runLocalIde` needs the installation path of the IDE to run (IntelliJ IDEA, Rider, ...) in the Gradle property `localIdePath`.
Set it outside the repository, e.g. in `~/.gradle/gradle.properties`:

```properties
localIdePath=/Applications/Rider.app
```

or pass it on the command line: `./gradlew runLocalIde -PlocalIdePath=<path>`.

## License

[Apache License 2.0](LICENSE)
