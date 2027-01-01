# Conventions for coding agents

deploy-azure deploys applications to Azure Functions, such as those built with the libraries of
[the backend project](https://github.com/the-backend-project/backend). It follows the conventions of
the backend's [AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md) where they apply here. In
particular:

- Target Java 25, and don't use language features or APIs newer than Java 25. Unlike the backend libraries, this isn't
  a JPMS module, as Pulumi and its providers aren't.
- Run `mvn verify` before opening a pull request. It needs no token: the build depends on nothing from GitHub Packages.
- After a change to what is deployed, or to `ContainerImage` or `FunctionPackage`, run `bin/test-application.sh`,
  which deploys the test application in `src/test/app` locally, without a database. It needs a `linux/amd64` machine
  with Docker; where there is none, as on arm64, CI runs it, so check the build of the pull request. The database and
  the migrate admin process are only tested by deploying to Azure (see "Building and testing" in the README).
- The deployment relies on what the README requires of an application, in
  [What an application has to do](README.md#what-an-application-has-to-do), and the test application does that for
  an application without a database. Don't rely on more of an application than that section describes. A change that
  needs more changes the requirements: describe it there and in the test application, and open an issue in the backend
  project, whose apps follow them.
- After adding or upgrading a dependency or plugin, record the checksums and sort `.mvn/checksums/checksums.sha256`
  with `LC_ALL=C sort`, as the backend project does (see the README).
- Keep the README in line with the change.

<!-- BEGIN shared conventions: copied from the-backend-project/agents, change them there -->
## Git and GitHub

- Work on an issue in a worktree of its own, outside the main checkout, never by switching branches in the main
  checkout. The user creates the worktree, by hand or with an editor, and starts the agent in it. The branch is
  named `issue-N-<slug>` after the issue.
- Don't rely on IntelliJ's MCP tools for code in a worktree: they only work on projects open in the IDE, which a
  worktree isn't, and answer from the main checkout or fail.
- Rebase onto `main` before the first push, and merge `main` into the branch after that. Don't force-push a branch that
  has been pushed.
- Don't add `Co-Authored-By` trailers for coding agents to commit messages.
- Title a pull request as a [Conventional Commit](https://www.conventionalcommits.org/en/v1.0.0/), such as
  `feat: Add a page` or `fix(api)!: Change a response`, as it is squash-merged with its title as the commit's title.
  `!` after the type or scope marks a breaking change, which the release takes its version from. In an app, merging a
  `feat`, `fix`, `perf` or `revert` releases and deploys it, and other types don't (see
  [Deploying each merged pull request](https://github.com/the-backend-project/agents#deploying-each-merged-pull-request)).
- The description of a pull request becomes the body of its commit on `main`, which the release takes its notes from
  (see [Releasing](https://github.com/the-backend-project/agents#releasing)). Lay it out in this order:
  1. What changed and why, for someone who uses the library or the app, with no heading: the text of the notes.
  2. `## How to adapt`, for a breaking change: what a repository that uses it has to change.
  3. What only a reviewer needs, such as which documentation was updated, or why none needed to change, under
     `## Review`. The notes leave out every heading but `## How to adapt`.
  4. `Closes #N`, for a pull request that resolves issue N, and other trailers, which the notes leave out too.

  Make the description final before turning on auto-merge, as the commit may get the description of that moment.
- When you create a repository in the organization, tell the user, so that an owner can take it over: until then you
  are its admin, and it has no rules for `main` (see
  [Repositories the agents create](https://github.com/the-backend-project/agents#repositories-the-agents-create)).
  Clone it next to the main checkout of this repository, in the directory the sandbox mounts.
- Add issues you create to the [project board](https://github.com/orgs/the-backend-project/projects/1), as Todo, if you
  have access to it.
- Pass the text of an issue, pull request or comment to `gh` with `--body-file`, from a file or from a quoted heredoc
  (`--body-file - <<'EOF'`), never with `--body`. Inside double quotes the shell runs whatever is in backticks, so
  Markdown code spans would be executed as commands and dropped from the text.
- Write a bare `@name` in issues, pull requests and comments only to notify that user. Put code and placeholders such as
  `@me` in backticks.

## Skills

The skills are in `.agents/skills`, which Claude Code finds through the symbolic link `.claude/skills`. Keep them free
of features only one agent has, such as argument placeholders or tool names. A tool that the environment gives every
agent, such as a tool of the editor the agents run in, may be named, if the skill also says what to do where the tool
is missing.

- `/fix N` takes issue N from the board to a pull request, following the conventions above. See
  [The `/fix` skill](https://github.com/the-backend-project/agents#the-fix-skill).
- `/fix` marks a pull request breaking, with `!` in its title and a section `## How to adapt`, when a repository that
  uses the library or the app has to change to take it, since the release chooses its version by the commits.
- `/release [V]` starts the repository's workflow Release, which releases the library to GitHub Packages, as version V
  or the one the commits since the last release call for, and opens a pull request in each repository that uses it,
  which raises the version and records the checksums. The workflow also runs on a schedule. The poms on `main` keep
  the version `0-SNAPSHOT`, which a release doesn't change. See
  [Releasing](https://github.com/the-backend-project/agents#releasing) and
  [The `/release` skill](https://github.com/the-backend-project/agents#the-release-skill).
- `/fix`, `/release` and this part of `AGENTS.md` are copied from
  [the-backend-project/agents](https://github.com/the-backend-project/agents), and a check fails when a copy differs.
  Change them there, not in a copy.
<!-- END shared conventions -->
