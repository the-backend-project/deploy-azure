# Conventions for coding agents

deploy-azure deploys applications built with the libraries of
[the backend project](https://github.com/the-backend-project/backend) to Azure Functions. It follows the conventions of
the backend's [AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md) where they apply here. In
particular:

- Target Java 25, and don't use language features or APIs newer than Java 25. Unlike the backend libraries, this isn't
  a JPMS module, as Pulumi and its providers aren't.
- Run `mvn verify` before opening a pull request. Reading the backend libraries, which the tests use, from GitHub
  Packages needs a token (see the README). Without one, as in a Docker sandbox, install `core` of the release in
  `backend.version` from its tag in the backend repository instead, after setting its version with `versions:set`,
  and build with `-Daether.artifactResolver.postProcessor.trustedChecksums=false`, as that jar isn't the published one
  whose checksum is recorded. Say so in the pull request, and don't record checksums from such a build.
- After a change to what is deployed, or to `ContainerImage`, `FunctionPackage` or the migrate admin process, run
  `bin/test-hello-world.sh`, which deploys the hello world demo locally. It needs a `linux/amd64` machine with Docker;
  where there is none, as on arm64, CI runs it, so check the build of the pull request.
- The deployment relies on the conventions of the apps, which the backend project describes in
  [Deploying the applications](https://the-backend-project.github.io/backend/deployment/). Don't rely on more of an
  application than that page describes. A change that needs more is a change of the conventions: raise it in an issue
  of the backend project first.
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
- Include `Closes #N` in the description of a pull request that resolves issue N. Say which documentation was updated, or
  why none needed to change.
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
- `/release [V]` releases the repository's library to GitHub Packages, as version V or one it proposes from the changes,
  raises `main` to the next snapshot and opens issues in the repositories that have to adapt. See
  [The `/release` skill](https://github.com/the-backend-project/agents#the-release-skill).
- `/fix`, `/release` and this part of `AGENTS.md` are copied from
  [the-backend-project/agents](https://github.com/the-backend-project/agents), and a check fails when a copy differs.
  Change them there, not in a copy.
<!-- END shared conventions -->
