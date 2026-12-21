# bob-crew

[![CI](https://github.com/eolivelli/bob-crew/actions/workflows/ci.yml/badge.svg)](https://github.com/eolivelli/bob-crew/actions/workflows/ci.yml)

> [!WARNING]
> **For testing purposes only. Not meant to be used in production.**
>
> bob-crew is an experimental extension for IBM Bob. It has no database: it keeps open sessions in memory, and
> archived ones as files on the server's disk.
> Its Keycloak setup uses Keycloak's embedded database, which Keycloak does not support in production. The
> wide-permission scripts run agents with `--trust` and `--auto-approve`. Do not run it on a machine that holds
> data or credentials you cannot afford to expose, and do not put it on a public network.

Run many [IBM Bob Shell](https://bob.ibm.com/docs/shell/features/acp) sessions on a server and drive
them from a browser.

`bob acp` speaks the [Agent Client Protocol](https://agentclientprotocol.com) on stdin/stdout, so
one process serves one local client. bob-crew runs each session's `bob acp` in a Docker container of
its own and puts an HTTPS API in front of them.

```
laptop                                             server machine
browser --http 127.0.0.1--> [bobcrew-ui] --HTTPS + Bearer JWT--> [bobcrew-server] --Docker API--> container: bob acp (one per session)
   |                         pages + proxy                        REST + SSE API     attach stdin/stdout
   |                              |                                     |
   +------ log in (HTTPS) ---> [Keycloak] <------ tokens, keys ---------+
```

Users log in with [Keycloak](#users-and-login-keycloak), whose roles decide who may use a server, who is an
admin, and what each user may ask for; or, without Keycloak, they are given tokens made on the server
machine.

Each container runs as a non-root user in `/opt/workspace`, sees no directory of the host and none of
its environment variables, and is removed when its session ends. The image carries every tool the
agent needs, so the server machine needs only Java and Docker. Optionally, and only where the server
allows it, a session can get a Docker Engine or virtual machines of its own
([capabilities](#capabilities-docker-and-virtual-machines)). By default containers have no resource
limits; sessions can [ask for some](#resources).
Users can upload files into a session's workspace, and a role can have a git repository cloned there
when the session starts. Each user can bring their own [Bob API key](#api-keys) instead of sharing the
server's. A closed session can be [archived](#archiving-a-session) on the server, to read, export or
[resume](#resuming-a-session) later, and a session whose agent crashed can be restarted where it stopped.
A CI job can run one session by itself, with [CI mode](#ci-mode-one-session-for-a-ci-job).

| Module | What it is |
|---|---|
| `bobcrew-server` | The service. Starts the agent containers, exposes the API over TLS, checks a JWT (from Keycloak, or made with `issue-token`) on every request. |
| `bobcrew-ui` | A small app for your laptop. Serves the web pages on `127.0.0.1`, logs you in with Keycloak, and forwards API calls with your token. |
| `bobcrew-ci` | [CI mode](#ci-mode-one-session-for-a-ci-job): `bobcrew-ci`, which runs one session for a CI job with a server and a UI of its own, and prints the session on standard output. |
| `bobcrew-fake-agent` | A scripted ACP agent, for tests and for trying things without a Bob API key. |
| `bobcrew-test-support` | For tests only: a real Keycloak in Docker with the project's realm. |
| `keycloak/` | The Keycloak realm, `bobcrew-realm.json`: roles, the UI's client, the user attributes for limits. |
| `docker/` | The session images: `bob-base` (the default), and `bob-java-python`, `bob-java` and `bob-power` (Docker, Vagrant/libvirt and Ansible) built on it. |
| `ui.template/` | A starting `~/.bobcrew/` for the UI: `ui.properties`, `secrets.json` and two example roles, Developer and Power User. |

Sessions live in memory: restarting the server ends them and removes their containers.

## Build

Needs Java 21, Maven and Node.js 18+ (for the UI's script tests). The server tests run the fake
agent in real containers, so they need a Docker daemon; without one they are skipped. The first run
pulls `eclipse-temurin:21-jre-ubi9-minimal` to build the test image, and Keycloak's image for the login
tests, which run a real Keycloak with the project's realm. Neither Bob nor an API key is needed.

```
mvn install
```

This also builds CI mode's distribution, `bobcrew-ci/target/bobcrew-ci-<version>.tar.gz`, and runs its end-to-end
test (`CiLauncherIT`, after packaging), which uses the test image the server's tests build.

With `BOBCREW_REQUIRE_DOCKER=true`, a missing Docker daemon fails the tests instead of skipping them. GitHub
Actions runs the whole build on
every push to `main` and every pull request ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)).

## Session images

The server never pulls images: every image a session uses must already be on the server's Docker.

```
scripts/build-images.sh                    # bobcrew/bob-base, bob-java, bob-java-python and bob-power (all :latest)
scripts/build-images.sh --only java-python # just one (base, java, java-python or power)
scripts/build-images.sh --refresh-bob      # reinstall the latest Bob Shell, keep the other layers
scripts/push-images.sh [-i key] user@host bobcrew/bob-java:latest   # or --all for every bobcrew/* image
```

`push-images.sh` streams `docker save | gzip` over ssh into `docker load` on the other side, and skips
images whose ID is already there. It sends only the layers the other side lacks: the bottom layers an
image shares with an image already there are left out of the archive (`scripts/drop-layers.py`), so after
a rebuild only the changed top layers cross the network. That needs python3 locally and Docker's classic
image store on the other side; with the containerd image store there, whole images are sent
(`BOBCREW_PUSH_FULL=true` forces that anywhere).

`bobcrew/bob-base` is Red Hat UBI 9 with Bob Shell (installed with the official installer), git, gh,
Node.js 22 and Linux Homebrew. Its entrypoint, `bobcrew-entrypoint`, is the contract with the server:

- the agent runs as uid 1000 (the server enforces `bobcrew.docker.user`) in `/opt/workspace`;
- standard input and output carry ACP, so nothing else may write to standard output;
- `/etc/bobcrew/profile.d/*.sh` are sourced before the agent starts: that is where an image adds
  `PATH` entries and tool settings (no login shell runs);
- the command is the server's `bobcrew.agent.command` (by default `bob acp ...`);
- in sessions with [capabilities](#capabilities-docker-and-virtual-machines) only, the container starts as
  root: `/etc/bobcrew/root.d/*.sh` run first, as root (to start daemons), then the entrypoint becomes the
  agent's user, and it refuses to run the agent as root;
- the session's secrets are files in `$BOBCREW_SECRETS_DIR` (`/run/bobcrew/secrets`), a tmpfs owned by the
  agent's user, mode 700, each file mode 400. The server writes them just after the container starts and then
  `.ready`; the entrypoint waits for that (up to a minute) before sourcing `profile.d`, so snippets can read
  them. They are never environment variables;
- git and GitHub are set up from secrets a role can pass: `GIT_USER_NAME` and `GIT_USER_EMAIL` become git's
  `user.name` and `user.email`; `GH_TOKEN` (or `GITHUB_TOKEN`) is read from its file when needed, by gh
  through the wrapper `/usr/local/bin/gh` and by git over `https://github.com` through the credential helper
  `git-credential-bobcrew`. It is never exported to the agent's environment nor copied to disk. (Variables
  of those names passed through the API's `env` still work.)
- Bob Shell's limit of 100 agentic turns per task is switched off (`session.maxTurns` is `0` in
  `~/.bob/settings/settings.json`, by `profile.d/30-bob-settings.sh`), so that long jobs are not stopped
  halfway. A `settings.json` among the [user profile files](#user-profile-files) that sets `session.maxTurns`
  keeps its value. Images built before this was added still stop at 100 turns ("Task limit reached"): rebuild
  them (`scripts/build-images.sh`) and copy them to the server (`scripts/push-images.sh`). To check an image:
  `docker run --rm --entrypoint ls bobcrew/bob-base /etc/bobcrew/profile.d` lists `30-bob-settings.sh`.
  The same script sets Bob's cost limit (`session.maxCost`) when the session was created with one
  ([Cost](#stopping-compacting-clearing-cost-and-container-metrics)); that value replaces a profile's.

`bobcrew/bob-java-python` ([`docker/bob-java-python`](docker/bob-java-python/Dockerfile)) is the
development template: JDK 21, Maven 3.9 and Python 3.11 (`python`, `python3` and `pip` are 3.11). It is
what the example Developer role uses. `bobcrew/bob-java` adds Gradle and Ant instead of Python.

For a stack of your own, copy one of them: build on `bobcrew/bob-base`, put PATH and tool settings in
a `profile.d` snippet, keep `USER bob` at the end, and name the image in a role.

`bobcrew/bob-power` ([`docker/bob-power`](docker/bob-power/Dockerfile)) is bob-java-python plus Docker
Engine (with compose and buildx), Vagrant with the libvirt provider (QEMU/KVM) and Ansible (`ansible-core`), for
sessions with the [docker and libvirt capabilities](#capabilities-docker-and-virtual-machines). QEMU and libvirt are not in UBI 9,
so they come from CentOS Stream 9.

## Quick start

On the server machine:

```
# 1. TLS certificate (private CA) and JWT signing secret, written to ./certs
scripts/gen-dev-certs.sh certs my-server.example.com

# 2. A token for each user (run where the secret file is)
export BOBCREW_JWT_SECRET_FILE=certs/jwt.secret
java -jar bobcrew-server/target/bobcrew-server-0.1.0-SNAPSHOT.jar issue-token --user alice --ttl 30d

# 3. The session images (or copy them here with scripts/push-images.sh)
scripts/build-images.sh

# 4. Start the server (reads certs/server.crt and certs/server.key by default)
export BOB_API_KEY=...            # the key Bob uses in sessions that bring none of their own (optional)
java -jar bobcrew-server/target/bobcrew-server-0.1.0-SNAPSHOT.jar
```

The server's user must be able to use Docker (for example, be in the `docker` group).

To try it without Bob, use the fake agent's test image (built by `mvn install` when Docker is there)
instead of setting `BOB_API_KEY`:

```
export BOBCREW_DEFAULT_IMAGE=bobcrew-fake-agent:test
export BOBCREW_AGENT_COMMAND=java,-jar,/opt/fake-agent.jar
```

The fake agent reacts to words in the prompt: `tool` (asks permission), `plan`, `usage` (a live `usage_update`, as Bob Shell 2.2.0 sends), `slow` (runs until
stopped), `background` (ends the turn, then keeps sending text until stopped), `crash`, `whoami` (its
user, uid and directory), `showenv NAME` (an environment variable),
`shell: COMMAND` (runs the rest of that line with `sh -c`, as the tests run `bobcrew-wakeup`),
`writefile` (writes `out/hello.txt`), `makelink` (a symbolic link `out/link` to `/etc/passwd`), `recall` (the
prompts its task has had, so you can see a resumed session remember) and `forget` (deletes its task, so that
resuming it fails). To a compaction it answers `Summary: ` and its task's prompts (with `slow` in the
instructions, it runs until stopped instead); with `FAKE_AGENT_NATIVE_COMPACT=true` in its environment (a session's
`env`) it compacts by itself instead, as Bob Shell 2.2.0 does. Its task export carries Bob's `task.costs`: 0.25 and 1000 tokens of
context per prompt. Like Bob it keeps its task on disk and offers `session/resume` and Bob's task export and
import.

On your laptop, `scripts/init-ui-config.sh` prepares `~/.bobcrew/` from [`ui.template/`](ui.template/README.md)
(it never overwrites a file). With the token and a copy of `certs/ca.crt`, edit `~/.bobcrew/ui.properties`:

```
bobcrew.ui.server-url=https://my-server.example.com:8443
bobcrew.ui.token=<the token>
bobcrew.ui.ca-file=/path/to/ca.crt
```

Multiple servers can also be configured:

```
bobcrew.ui.servers.prod.url=https://prod.example.com:8443
bobcrew.ui.servers.prod.token=<token>
bobcrew.ui.servers.prod.ca-file=/path/to/prod-ca.crt

bobcrew.ui.servers.dev.url=https://dev.example.com:8443
bobcrew.ui.servers.dev.token-file=/path/to/dev.token
bobcrew.ui.servers.dev.ca-file=/path/to/dev-ca.crt
```

then start the UI and open <http://127.0.0.1:8642>:

```
java -jar bobcrew-ui/target/bobcrew-ui-0.1.0-SNAPSHOT.jar
```

## Deploying to another machine

From a checkout with the jars built (`mvn install -DskipTests`) and the images built
(`scripts/build-images.sh`), over ssh:

```
scripts/push-images.sh [-i key] user@host --all     # the session images (skips what is already there)
BOB_API_KEY=... scripts/deploy-remote.sh [-i key] user@host   # copy, certify and (re)start the server
scripts/connect-ui.sh [-i key] user@host             # run the UI here against it
scripts/deploy-remote.sh [-i key] user@host --stop   # stop it
```

The remote machine needs Java 21, openssl and Docker usable by that user; Bob itself lives in the
images. `deploy-remote.sh` starts the server with `scripts/start-server-wide.sh`, which runs Bob with
`--auto-approve`, MCP servers and subagents, and allows file downloads. Read its header before using it.

The remote server's settings are in `~/bobcrew/server.env` (mode 600) on that machine. `BOB_API_KEY` and
`BOBCREW_ALLOWED_CAPABILITIES`, when set where you run `deploy-remote.sh`, are written there (over ssh's standard
input, never a command line), replacing earlier values of the same names and keeping the file's other lines; when
unset, what the file has stays. When the remote's `DOCKER-USER` iptables chain drops traffic (a restrictive host
firewall) and has no rule for Docker's bridges yet, and the remote user may run `sudo` without a password, the
script inserts `-i br-+ -j RETURN` and `-i docker0 -j RETURN` at its top, so that sessions can reach the
network. Those go before rules added to `DOCKER-USER` earlier, so insert rules that block sessions' traffic (see
[Security](#security)) after deploying, with `-I`, so that they come first.

| Script | Does |
|---|---|
| `scripts/gen-dev-certs.sh` | Private CA, server certificate and JWT secret |
| `scripts/build-images.sh` | Builds the session images |
| `scripts/push-images.sh` | Copies images to another machine's Docker over ssh |
| `scripts/deploy-remote.sh`, `scripts/connect-ui.sh` | Run the server on another machine, and the UI here against it |
| `scripts/deploy-keycloak.sh`, `scripts/keycloak-user.sh` | Run Keycloak on a machine, and manage its users |
| `scripts/start-server-wide.sh` | Starts the server with permissive agent settings |
| `scripts/init-ui-config.sh` | Prepares `~/.bobcrew/` from `ui.template/` |

## Users and login (Keycloak)

With [Keycloak](https://www.keycloak.org) as identity provider, users log in in the browser with their own
account, and an administrator manages who may do what in one place for all servers. Keycloak must be reachable
at one address by the users' browsers, their UIs and every server. It can run on a machine of its own or next
to a server; in production it is usually a service of its own already, and only the realm needs importing.

```
scripts/deploy-keycloak.sh [-i key] user@kc-host                       # Keycloak in Docker on kc-host:8543
scripts/keycloak-user.sh [-i key] user@kc-host add alice               # prints a temporary password, once
scripts/keycloak-user.sh [-i key] user@kc-host add bob --admin --cap docker --max-sessions 8 --max-memory 32GB
BOB_API_KEY=... scripts/deploy-remote.sh [-i key] user@host \
    --keycloak https://kc-host:8543/realms/bobcrew --keycloak-ca ~/.bobcrew/keycloak-ca.crt
scripts/connect-ui.sh [-i key] user@host \
    --keycloak https://kc-host:8543/realms/bobcrew --keycloak-ca ~/.bobcrew/keycloak-ca.crt
```

Then open <http://127.0.0.1:8642> and click **Log in**. Each person runs their own UI and logs in there; the
UI keeps the tokens in its memory (never in the browser), refreshes them, and uses the login for every
configured server without a token of its own. **Log out** ends the login at Keycloak too. A user given a
temporary password chooses their own at the first login.

`deploy-keycloak.sh` runs `quay.io/keycloak/keycloak` (pinned) as the container `bobcrew-keycloak`, over HTTPS
only, with a certificate from a private CA made on that machine (its `ca.crt` is copied to
`~/.bobcrew/keycloak-ca.crt`), or with yours (`BOBCREW_KEYCLOAK_CERTS`). Its data, users included, is on the
Docker volume `bobcrew-keycloak-data` in Keycloak's embedded database: fine for trying things, not supported
by Keycloak for production (back it up, or move to PostgreSQL). The realm is imported at the first start only,
so changes made in Keycloak survive redeploys. The admin console is at `https://kc-host:8543/admin` (user
`admin`; the password is in `~/bobcrew-keycloak/admin.password` on that machine, and is never printed). Read
the script's header for the settings.

The realm, [`keycloak/bobcrew-realm.json`](keycloak/bobcrew-realm.json), defines:

| In Keycloak | Means on bob-crew servers |
|---|---|
| role `bobcrew-user` | May use the servers at all; others in the realm get 403 |
| role `bobcrew-admin` | May see, use, share and close every session (as `BOBCREW_ADMIN_USERS`) |
| roles `bobcrew-cap-docker`, `bobcrew-cap-libvirt` | May ask for that [capability](#capabilities-docker-and-virtual-machines), where the server allows it too |
| attributes `bobcrew_max_sessions`, `bobcrew_max_memory`, `bobcrew_max_cpus` | The user's own limits, instead of each server's per-user ones (`BOBCREW_MAX_SESSIONS_PER_USER`, `BOBCREW_MAX_MEMORY`, `BOBCREW_MAX_CPUS`); memory and CPUs at most the server's ceilings (`BOBCREW_CEILING_MEMORY`, `BOBCREW_CEILING_CPUS`, by default the machine's) |
| client `bobcrew-ui` | The UIs: public (every user runs one, so it has no secret), authorization code with PKCE, callback `http://127.0.0.1/login/callback` on any port |

The user name on bob-crew is Keycloak's `preferred_username`: it owns sessions and is what sessions are shared
with. `keycloak-user.sh` adds, updates, shows, disables, enables and deletes users, makes new temporary
passwords, and lists users with their roles; the admin console does the same and more.

Tokens made with `issue-token` keep working next to Keycloak's, for scripts and for servers without Keycloak.
They name their user in `sub`, get every capability the server allows and its limits, and are admins only
through `BOBCREW_ADMIN_USERS`. Both kinds share one name space: a token for `alice` acts as Keycloak's
`alice`, so make tokens only for Keycloak users' names or for names that are not in Keycloak.

Without the scripts: give the server `BOBCREW_OIDC_ISSUER_URI` (and `BOBCREW_OIDC_CA_FILE` for a private CA), and
the UI `bobcrew.ui.oidc.issuer-uri` (and `bobcrew.ui.oidc.ca-file`) in `~/.bobcrew/ui.properties` with no
`token` or `token-file`; a server with a token of its own keeps using it.

## Roles

A role is a named kind of session ("QA Tester", "Java developer", ...): a first prompt, the Docker image
to run, and the secrets to give it. Roles exist only in the UI app: the server never sees
them. Each role is a Markdown manifest in `~/.bobcrew/roles/` (or the directory
in `bobcrew.ui.roles-dir`), next to `ui.properties`. The file name without `.md` is the role's id
(letters, digits, `.`, `_`, `-`; up to 100 characters).

```
---
name: QA Tester
description: Exercises the application and reports defects
image: bobcrew/bob-java:latest
secrets: GH_TOKEN, JIRA_TOKEN
---
You are a QA tester. Clone the repository, run the application, try to break it, and report each
defect with the steps to reproduce it.
```

[`ui.template/roles/developer.md`](ui.template/roles/developer.md) is a complete example: a Java and
Python developer in `bobcrew/bob-java-python`, given `GH_TOKEN`, `GIT_USER_NAME` and `GIT_USER_EMAIL`,
told to work per ticket with unit tests, the ticket id in commit messages, and a subagent review of each
patch before committing (which needs a server running Bob without `--disable-subagents`).

The front matter is optional. It understands `name` (default: the id), `description`, `image` (default:
the server's `bobcrew.docker.default-image`), `repository` and `branch` (below), `capabilities`
([Capabilities](#capabilities-docker-and-virtual-machines)), `memory` and `cpus` ([Resources](#resources)),
and `secrets`: names of
secrets, separated by commas or spaces (`env`, the older name, still works the same way). When a session is
created with the role, the UI app reads their values from `~/.bobcrew/secrets.json` (or
`bobcrew.ui.secrets-file`) on the machine it runs on, a JSON object such as
`{"GH_TOKEN": "github_pat_...", "JIRA_TOKEN": "..."}`, and passes them to the session, where each becomes a
file in `/run/bobcrew/secrets` and the first prompt tells the agent which are there. Never the UI's own
environment: a session gets what you put in that file for sessions, nothing that merely happens to be exported
in your shell. The file must be readable by you only (`chmod 600`), or the UI refuses to create
sessions (the file may hold your [API key](#api-keys), which every session takes); it is read for every new session. The values never go through the browser, and a secret
the file does not have is left out (the page says which). The browser cannot choose an image or secrets
without a role. The rest of the file is the prompt. Files that are not `.md`, are symbolic links, are larger than 64 KiB, have an
empty prompt, or come after the first 200 are ignored (a warning is logged). The directory is read on every
request, so changes show up without restarting the UI.

A role can start every session with a repository checked out:

```
---
name: Cassandra developer
image: bobcrew/bob-java-python:latest
secrets: GH_TOKEN, GIT_USER_NAME, GIT_USER_EMAIL
repository: https://github.com/datastax/cassandra
branch: main
---
...
```

When the session is created, the server clones the repository into the workspace, at
`/opt/workspace/<name>` (`cassandra` here): a shallow clone (`--depth 1`) of that branch only, or of the
default branch when `branch` is left out. It runs `git` in the container as the session's user, through
the image's entrypoint, so with bob-base a `GH_TOKEN` among the role's secrets also opens private
GitHub repositories. Session creation waits for the clone (up to `bobcrew.git.clone-timeout`, 10 minutes)
and fails, leaving nothing behind, if git does. The first prompt then carries a short note telling the
agent where the repository is and that it is shallow; the note is not shown as part of the user's text,
and it is left out after a **Clear** that deleted the workspace. Only `https://` URLs are accepted, never with
credentials in them. The role's repository and branch are defaults: they fill the **Repository** and **Branch**
fields under **Options**, where they can be changed or emptied before the session starts (and a repository can
be named there for a role that has none, or without a role).

A role can ask for [capabilities](#capabilities-docker-and-virtual-machines) (`capabilities: docker, libvirt`) and
[resources](#resources) (`memory: 16GB`, `cpus: 4`);
[`ui.template/roles/power-user.md`](ui.template/roles/power-user.md) is an example, with `bobcrew/bob-power`.

When creating a session, the **Role** list next to the title (shown when there are roles) can pick
one: once the session exists, the UI sends the role's prompt to it as the first prompt, and a blank title becomes
the role's name. The **ⓘ** button next to the list shows everything the selected role sets, and its manifest.
The **Roles** button in the sidebar lists the roles and shows each manifest; it is read-only.

## API keys

Bob needs an API key, and a session gets it in one of two ways:

- **The user's own**: put it in `~/.bobcrew/secrets.json` as `BOB_API_KEY`, next to the other secrets:
  `{"BOB_API_KEY": "...", "GH_TOKEN": "github_pat_..."}`. Every session that UI creates then runs with it,
  whatever its role (roles need not list it), and the session's header says "own API key". This is the way for
  a server with several users: each works, and is billed, with their own key, and the server needs none.
- **The server's**: `BOB_API_KEY` in the server's environment (`server.env` for a remote one), used by the
  sessions that bring none. Leave it unset to make every user bring their own.

`BOB_API_KEY` is the one name in the secrets file that is not a secret like the others. Secrets become files
in the container, but Bob reads its key from its environment only, so the UI app sends it apart (`apiKey`) and
the server sets `BOB_API_KEY` and `BOBSHELL_API_KEY` in that session's container. It is therefore fixed for the
life of the session: **Refresh secrets** does not change it, and a new key in the file applies to the sessions
created from then on. Like the secrets, anyone who can use the session can have the agent reveal it.

## Refreshing secrets (expiring tokens)

Secrets are given to a session when it is created, and credentials expire: a GitHub fine-grained personal
access token lasts days or months, and GitHub has no way to renew one but by hand on its website. To replace
it in sessions that are running, make the new token, put it in `~/.bobcrew/secrets.json`, and click **Refresh
secrets** in the session's header, or **Refresh secrets in my sessions** in the sidebar for all your open
sessions. The UI app reads the file again and sends the values it has now for the secrets the session was
created with; the server replaces their files in the running container and runs the image's setup again, so
with bob-base `gh` and `git` use the new token from the next command on, and `GIT_USER_NAME` and
`GIT_USER_EMAIL` apply too. The agent is not restarted, and the conversation shows who refreshed which
secrets (names only).

Only the secrets a session was created with can be replaced, not new ones added; a secret the file no longer
has stays as it was, and the page says which. Only the session's owner (or an admin) may: the session then
acts with their credentials. It happens when you click, with the UI running: nothing renews a token by itself.

## User profile files

Files in `~/.bobcrew/user-profile/` (or `bobcrew.ui.user-profile-dir`) on the UI's machine are copied into the
home directory of every new session's user, `/home/bob/`, keeping their relative paths: dotfiles and tool
settings such as `.gitconfig`, `.m2/settings.xml` or scripts in `bin/`. They apply to every session that UI
creates, with or without a role. The server writes them before the agent starts, as the session's user, mode
600 (700 for files executable on your machine), replacing what the image has there.

The directory is read for every new session, so changes apply to the next one. It must not be readable by
other users of your machine (`chmod 700`; `scripts/init-ui-config.sh` creates it so), or the UI refuses to create
sessions. Symbolic links and special files are skipped, at most 16 directories deep. Limits: 64 files, 256 KiB
each, 1 MiB in all. Paths under `.bobcrew/` are refused.

These are ordinary files, not [secrets](#roles): they stay on the container's disk, readable by the agent
and by anyone who can use the session. A `settings.xml` with passwords in it is handed to whoever you share
the session with.

## Archiving a session

**Close session** asks whether to archive it. **Close and archive** stops the agent and removes its container
as closing always does, but keeps the transcript on the server: the session's details and its events (the last
`bobcrew.event-buffer-size`, 5000 by default), not the workspace's files. Archived sessions are listed under
**Archived sessions** at the bottom of the sidebar; selecting one shows its transcript as it was, read-only, with
**Export transcript** and **Delete archive** (which removes it from the server for good).

An archived session can be read by those who could use it when it was closed (its owner, the users it was shared
with then) and by admins; only its owner or an admin can delete it. Each user may keep
`BOBCREW_MAX_ARCHIVES_PER_USER` of them (100 by default); beyond that, closing with archive is refused, and the
session stays open, until they delete some. Archives are files on the server, under `BOBCREW_ARCHIVE_DIR`
(`archive` in its working directory, so `~/bobcrew/archive` for a server deployed with `deploy-remote.sh`): one
directory per session, named by its id, with `info.json` and `events.json`. They survive restarts and can be
backed up, or removed by hand.

## Resuming a session

Bob keeps each conversation as a *task* in its own database in the container (`~/.bob/db`), and its ACP server can
reopen one (`session/resume`) and export or import one (`_bob/task/export`, `_bob/task/import`, Bob's own
extension). bob-crew uses them two ways:

- **After a crash**: when a session's agent stops (the container ended: an out-of-memory kill, Bob exiting, a
  `crash`), the session is *failed*, and its owner (or an admin) gets a **Restart** button. It starts the same
  container again, so the workspace, Bob's database and whatever was installed are as they were, writes the
  session's secrets again (from `~/.bobcrew/secrets.json`, as **Refresh secrets** does; their tmpfs is new), and
  resumes Bob's task. Commands that were running are not: the agent is told so with the next prompt.
- **From the archive**: **Close and archive** also asks Bob for its task export, kept with the archive
  (`agent.json`). An archived session that has it shows **Resume**: it opens again, with the same id, in a new
  container (the archived image, capabilities and resources, checked again against what the user may have now),
  with its secrets, API key and user profile files from this computer as for a new session, and the repository
  cloned again; Bob imports the task and goes on with it. The transcript continues where it stopped, and the
  archive is deleted: the session is live again. Files the workspace had are gone, except the repository as it is
  upstream (changes that were not pushed are lost), and the agent is told so with the next prompt.

When the agent cannot resume its task (an archive made before this existed has no export, and cannot be resumed;
an agent that lost its task, or does not support resuming), the session still opens, with a new conversation, and
the transcript says so. A server restart still loses the open sessions: it removes this instance's containers
when it starts.

## Exporting a session

Each message, tool call and plan in a session has a **Copy** button beside it (it shows when the pointer is on
the box), which puts the box's plain text on the clipboard: a message as it was written, a tool call as its
title, input and output.

Every box in the conversation shows, as a tooltip, when it happened (in your time zone, with how long ago
that was). A message that streams in shows the time of its first part. The exported transcript carries the
same as a tooltip on each box, as UTC to the second.

In the prompt box, **Enter** sends and **Shift+Enter** starts a new line. **Up arrow** in an empty box brings back
your last prompt in this session, to send again or to change.

The **Export transcript** button in a session's header downloads the whole session as one
standalone HTML page, gzipped (`<title>-<date>.html.gz`; `gunzip` it, then open it). It is built in
the browser from the events the page has received, so it contains what the server still holds: the
last `bobcrew.event-buffer-size` events (5000 by default), and the page says so when the start of a
session is missing. The file has no scripts and carries a Content-Security-Policy that blocks all
network access. Fenced code blocks in messages (```` ```markdown ````, ```` ```java ````, ...) are shown as code
with their language, in the page with a **Copy** button of their own, in the export as they are.

**Export Bob task** downloads what Bob Shell's `/export json` or `/export markdown` writes (pick the format
beside the button), which is what Bob's team asks for in a bug report: the agent's own record of the
conversation (Bob's task, with its messages, tool calls and costs), not bob-crew's transcript. The server asks
the agent for it when you click (`_bob/task/export`); a session whose conversation was compacted or cleared has
several Bob tasks, and the file has them all, oldest first, as Bob's export of several tasks does
(`bob-tasks-<id>-<date>.json`; one task: `bob-task-<id>-<date>.json`). For an archived session it is the export
kept when it was archived (the task it had then). The Markdown is Bob's own rendering of the JSON, made in the
browser. It holds whatever was said and printed in the session: read it before attaching it to a ticket.

The **Bell** checkbox in a session's header (off by default) plays a short two-note sound when the
selected session needs you: its turn ended, it asks for a permission, or it failed. It rings whether the
browser tab is in front or in the background, but only for the session you have open; opening a session
never rings for what it already holds. The sound is made in the browser (no audio file), and the choice is
remembered in that browser.

The **Theme** selector at the bottom of the sidebar chooses the colours: *System* (the default, follows the
browser's light or dark setting), *Light* or *Dark*. The choice is remembered in that browser (`localStorage`,
key `bobcrew.theme`; *System* stores nothing).

## Uploading files

**Upload files** in a session's header picks one or more files from your computer and puts them in the
session's workspace, in `/opt/workspace` or a folder below it (created if needed); dropping files on the
conversation uploads them to `/opt/workspace` directly. A file of the same name is replaced. The files are
written by the session's own (non-root) user, so they land only where the agent itself could write, and
never through a symbolic link. While a file goes out, a bar under the header shows how much has been sent,
the rate and the time left; **Cancel upload** stops it (the file is not written, nor the ones after it), up to the
moment it is all sent and the server writes it into the container. Every upload shows in the conversation with who made it. The limit is
`bobcrew.max-upload-size` (200 MB) per file; `BOBCREW_FILE_UPLOADS_ENABLED=false` turns uploads off.

## Stopping, compacting, clearing, cost and container metrics

**Stop** in a session's header asks the agent to end its turn. It stays usable after a turn ended while the agent
still sends work it started (Bob can leave a command running past its turn). A turn has no time limit unless the
server sets one (`BOBCREW_PROMPT_TIMEOUT`); when it passes, the agent is asked to stop and the transcript says so.

**Compact** in a session's header frees the agent's context window without losing the thread, like Bob Shell's
`/compact` in its terminal (on its own, Bob compacts only when the context is 90% full). You may give instructions
for the summary.

Bob Shell 2.2.0 and later offer `/compact` over ACP (an agent that lists a `compact` command), and then bob-crew
asks Bob for it: Bob summarises its own task, keeps it (and its costs) and goes on from the summary; the
transcript shows a turn with no text, since Bob does not send the summary, then "conversation compacted". The
notes a first prompt carries go with your next prompt again. If there is nothing to compact yet, or the
compaction is stopped, an error says so and the conversation goes on as before.

With older Bob versions bob-crew does it itself: the agent writes a summary of the conversation, with Bob's
own template, as a turn of its own that you see in the transcript and can stop. Then it goes on in a new agent
session (for Bob, a new task) in the same container, in the same mode. The summary goes before your next prompt,
with the notes a first prompt carries (repository, secrets, file links). The transcript keeps everything. If the
summary is stopped or fails, the conversation goes on as before. The summary waits in the server's memory until
your next prompt, so archiving the session in between loses it.

**Cost** in a session's header asks the agent what the session has cost so far, in Bobcoins, and how full its
context is: "1.24 Bobcoins · context 84k / 270k (31%)". The server asks for Bob's task export
(`_bob/task/export`, which carries the task's costs), only when you click: an export carries the whole
conversation. The cost adds up every Bob task the session has had (a compaction or a clear starts a new
one); the context is the current task's, as of its last request to the model. The window is the session's
setting: ACP does not say which model a turn uses, and Bob's models (`premium-shell`) have 270000 tokens.

Bob Shell 2.2.0 and later also report usage as they go (`usage_update`, after each request to the model), and the
same line then stays current by itself: the cost since the session started or was last cleared (the page carries
a compacted task's cost over), and the context out of the window Bob reports (the session's setting when it reports
none). It is worked out from the session's events, so it is there when you open the session again; Cost still asks
for Bob's own records of every task. In [CI mode](#ci-mode-one-session-for-a-ci-job) each turn's end line carries
the same figures.

Under **Options** when creating a session, **Cost limit** sets Bob's `session.maxCost`: the most one Bob task may
cost, in Bobcoins; empty means no limit, the default. Bob checks it before each turn, so the turn that crosses it
finishes, and the next is refused: the transcript says "turn ended: refused (... cost limit ...)". A compaction
or a clear starts a new task, from nothing again. The image applies the limit (`profile.d/30-bob-settings.sh`), so
images built before it existed ignore it: rebuild them. **Context window** (default: the server's,
`BOBCREW_CONTEXT_WINDOW`, 270000) only sets what Cost measures the context against; Bob takes its own from
the model. Both stay with the session when it is archived and resumed.

**Clear** in a session's header starts the conversation over in the same container. It asks whether to
keep the workspace's files (useful when the agent has cloned a repository there) or delete them.

**Metrics** opens a small panel with the container's state, uptime, CPU, memory (used and limit),
process count, network and disk I/O. It is fetched only while the panel is open, every 5 seconds.

## Wake-ups: coming back to something later

An agent only acts during a turn, and only a client starts turns: nothing in Bob Shell schedules one, and a
command it leaves running does not wake it when it ends (it learns of it at the next prompt), so an agent asked to
"poll the cluster every few minutes" can only claim it will. bob-crew is the agent's client, so it does the
waiting: sessions in images built on bob-base have `bobcrew-wakeup`, and the first prompt (and Bob's global rules,
`~/.bob/rules/bobcrew-waiting.md` in the image) tells the agent to use it, then end its turn:

```sh
bobcrew-wakeup --in 30m "MESSAGE"                                    # once
bobcrew-wakeup --every 15m --for 8h "MESSAGE"                        # until the deadline or a cancel
bobcrew-wakeup --until './check-run.sh' --every 5m --for 10h "MESSAGE"  # when the command exits 0
bobcrew-wakeup --list ; bobcrew-wakeup --cancel w1|all
```

The command writes a request into `/run/bobcrew/wakeups` (a tmpfs of the session's user). When the turn ends,
the server collects it, schedules it, and writes back what is scheduled (for `--list`); a request it refuses (past
its limits, an unknown id) is an `error` event and a note on the agent's next prompt. When a wake-up comes and the
session is idle (otherwise once it is), the server starts a turn with the agent's message, as a `wakeup` event in
place of a `user_prompt`; for `--until`, with the command's exit code and output. `--until` checks run in the
container as the session's user, through the image's entrypoint (so `profile.d` applies), at most 2 minutes each,
without the model: waiting costs nothing, each wake-up costs one turn (the session's cost limit applies). If the
deadline passes first, the agent is woken anyway with the last output.

The UI lists a session's pending wake-ups above the transcript, each with **Cancel** (anyone who may use the
session may). Clearing the conversation cancels them. They live in the server's memory, so a server restart or
archiving ends them; while the agent is stopped (failed) they wait, and go on if the session is restarted. An idle
session with a wake-up pending is not closed for inactivity. `bobcrew.wakeups.*` sets the limits: `enabled` (`BOBCREW_WAKEUPS_ENABLED`, true),
`max-per-session` (5), `min-interval` (1m, the shortest delay or interval), `max-duration`
(`BOBCREW_WAKEUP_MAX_DURATION`, 24h, also the default `--for`) and `check-timeout` (2m).

## Capabilities: Docker and virtual machines

Some work needs more than the agent's container: integration tests that start containers
(Testcontainers, `docker compose`), or virtual machines with Vagrant. A session can ask for two
capabilities, each allowed separately by the server:

| Capability | The agent gets |
|---|---|
| `docker` | A Docker Engine of its own, inside the session's container (`docker`, `docker compose`, `docker buildx`); not the server's Docker, so nothing it starts shows up there |
| `libvirt` | A libvirt daemon for QEMU/KVM virtual machines, which Vagrant's libvirt provider uses |

None is allowed unless the server says so, for example `BOBCREW_ALLOWED_CAPABILITIES=docker` or
`docker,libvirt`. Then each session must ask: the role's `capabilities: docker, libvirt`, or the
**Docker** and **Virtual machines** boxes under **Options** below the role list (each shown only when the
selected server allows it or the role asks for it; a role's capabilities are ticked to begin with, and can be
unticked to start the role with only some of them, or none). The image must have the tools:
`bobcrew/bob-power` has both. A session asking for one the server does not allow gets 403. With Keycloak, a
user also needs the capability's role (`bobcrew-cap-docker`, `bobcrew-cap-libvirt`): the server's setting is
the most anyone gets there.

How it works: a session with any capability gets a privileged container, started as root, with
`BOBCREW_CAPABILITIES` listing what it asked for. `bobcrew-entrypoint` runs the image's
`/etc/bobcrew/root.d/*.sh` as root (bob-power's start `dockerd` for `docker` and `libvirtd` for `libvirt`,
only those asked for, logging to `/var/log/bobcrew/`), then runs the agent as `bobcrew.docker.user` with that
user's groups (`docker`, `kvm`, `libvirt` in bob-power); it refuses to start the agent as root. Docker's and
libvirt's data are in anonymous volumes, removed with the container, so everything the agent started goes
when the session is closed. A **Clear** that deletes the workspace runs as root here, since the agent's own
containers leave files owned by root. Nested containers and virtual machines need memory: ask for it (see
[Resources](#resources)).

Virtual machines need `/dev/kvm` on the server (hardware virtualisation; nested virtualisation when the
server is itself a VM). Vagrant's default provider is libvirt, synced folders use rsync (no NFS in the
container), and boxes must support libvirt (`generic/ubuntu2204`, `generic/rocky9`, ...). Images and boxes
are downloaded from the internet as usual. On hosts with libvirt installed, AppArmor confines
`/usr/sbin/libvirtd` even inside containers, so bob-power runs a copy from `/usr/local/libexec/bobcrew/`.

**This gives up the container's isolation.** Both capabilities need a privileged container, which can reach
the server's devices and kernel, and the agent's groups are as good as root in the container: whoever can use
such a session (its owner, the users it is shared with, admins) can become root on the server. Allow
capabilities only on a server dedicated to users you trust with that, and with Keycloak give their roles only
to those users.

## Resources

By default a session's container may use 8GB of memory and 4096 processes, with no CPU limit. A session can
ask for its own limits:
`memory` (such as `8GB` or `512MB`) and `cpus` (such as `2` or `0.5`), in its role's front matter, in the
**Memory** and **CPUs** fields under **Options** (filled from the role, and changeable), or in the API's
`resources`. The server can set defaults for sessions that ask for nothing (`BOBCREW_MEMORY_LIMIT`,
`BOBCREW_CPUS`) and caps on what they may ask for (`BOBCREW_MAX_MEMORY`, `BOBCREW_MAX_CPUS`; a session
asking for nothing then gets the cap). A request above a cap is refused with 400; with no cap a session may
ask for more than the default. `BOBCREW_PIDS_LIMIT` caps the number of processes in every container. Set a
default to `0` to remove it, at the risk of one session taking the whole machine down. The session header shows what a session got.

With Keycloak, a user's attributes `bobcrew_max_memory` and `bobcrew_max_cpus` replace the caps for that user
(higher or lower), and `bobcrew_max_sessions` replaces `BOBCREW_MAX_SESSIONS_PER_USER`. The caps from attributes
are never above the server's ceilings, `BOBCREW_CEILING_MEMORY` and `BOBCREW_CEILING_CPUS` (by default the Docker
host's memory and CPUs). A default above a user's cap is lowered to it.

## CI mode: one session for a CI job

`bobcrew-ci` runs one session from a CI job (Jenkins, say), without a bob-crew server of its own to manage. It
starts a server and a UI for the job, creates the session, sends it the prompt, prints everything the session does
on standard output (so the job's console shows it), and ends when the agent is done, with an exit code that says how
it went. Meanwhile people can follow the session, and talk to the agent, in the UI, from their own browser.

```
Jenkins job
  └─ bobcrew-ci (prints the session, sets the exit code)
       ├─ bobcrew-server   HTTPS on 127.0.0.1 only, one session, permission requests approved automatically
       ├─ bobcrew-ui       HTTPS on --ui-address/--ui-port, for whoever has the job's UI token
       └─ container: bob acp (the image must already be on the machine)
```

Unpack `bobcrew-ci-<version>.tar.gz` on the CI machine (Java 21 and Docker, with the session's image loaded, for
example with `scripts/push-images.sh`), and run `bin/bobcrew-ci`:

```
bobcrew-ci --config-dir /var/lib/jenkins/bobcrew \
           --prompt-file task.md --role developer \
           --repository https://github.com/org/repo --branch main \
           --input fixtures=$WORKSPACE/fixtures \
           --ui-host ci-agent-7.example.com --timeout 2h --output-dir $WORKSPACE/bobcrew
```

- **`--config-dir`** has what `~/.bobcrew` has for the UI: `secrets.json` (mode 600; its `BOB_API_KEY` is the
  session's API key), `user-profile/` and `roles/`. With `--role`, the role gives the image, the secrets and the
  repository. Without one, `--image` names the image (or the server's default), and **every** secret of
  `secrets.json` is given to the session.
- **`--input NAME=DIR`** (repeatable) mounts a host directory read-only at `/opt/inputs/NAME`, and the agent's first
  prompt lists the inputs. Bob's file tools refuse paths outside `/opt/workspace` unless its settings allow it, so
  for a session with inputs `bob-base` sets `approval.outsideWorkspaceAllowed` and `enableOutsideWorkspace` for the
  `read` group (reading only; images older than this change need rebuilding), and the prompt tells the agent to fall
  back on `ls` and `cat`. Docker relabels the directory for SELinux (`:z`, shared), so containers may read it on
  Fedora or RHEL. That changes the labels of its files on the host for good, so give a directory of its own, never
  a system directory or a home directory: the server refuses those. The agent runs as uid 1000 in its container,
  so the files must be readable by that uid (or by everyone).
- **The UI** is the one way in from other machines, always over HTTPS: `--ui-tls-cert` and `--ui-tls-key` (PEM),
  or else a self-signed certificate for `--ui-host` (by default this machine's name), whose SHA-256 fingerprint is
  printed and which is kept in `OUTPUT_DIR/ui-cert.pem`, so that people can check it against what their browser
  shows. It answers only to `--ui-host` and the loopback names, and asks for the job's **UI token**:
  `$BOBCREW_CI_UI_TOKEN` (at least 32 characters; a Jenkins credential is the way to give it), or else a random one
  written to `OUTPUT_DIR/ui-token` (mode 600). The token is never printed. `https://HOST:PORT/ci-login.html#token=...`
  logs a browser in at once (the part after `#` does not leave the browser). Logging in gives a cookie
  (`Secure`, `HttpOnly`, `SameSite=Strict`) that lasts as long as the job; in the UI, the session opens by itself,
  and Close ends the job.
- **Permission requests** are approved at once, with the agent's "always allow" option ("allow once" when it offers
  no other), and recorded as such (`permission_resolved` with `data.auto`): the agent runs every command it wants
  to, with the session's secrets. Give a CI job only the secrets it needs.
- **The job ends** when the agent's turn has ended, the session is idle and no [wake-up](#wake-ups-coming-back-to-something-later)
  is pending (a wake-up is the agent's way of coming back later, so the job waits for it); or when the session
  fails, someone closes it, or `--timeout` passes (the agent is then stopped). `--linger 15m` keeps the UI up that
  long after the agent is done, for people to look at the result or send more prompts (a new prompt starts the
  wait again).
- **Exit codes**: `0` the agent ended its turn (`end_turn`), `1` the session failed or its last turn ended
  otherwise, `2` the agent refused (Bob's cost limit), `3` `--timeout` passed, `4` bad options or setup, `130`
  interrupted (Jenkins' Abort): the agent is stopped and the session archived first.
- **Output** (`--output-dir`, default `./bobcrew-ci-output`): `logs/server.log` and `logs/ui.log`,
  `events.ndjson` (every event, one JSON object per line), `archive/<session id>/` (the session's
  [archive](#archiving-a-session): details, events and Bob's own export, which a bob-crew server can resume), and
  `ui-token` and `ui-cert.pem` when the launcher made them. Key material (the server's certificate, its JWT secret
  and token) lives in a temporary directory, mode 700, deleted at the end.
- Thoughts and tool output stay out of the console unless `--show-thoughts` and `--show-tool-output` say otherwise.
  `--server-property name=value` passes any other server setting (`bobcrew.docker.memory-limit=16GB`, say).

A Jenkins pipeline stage:

```groovy
stage('Bob') {
  steps {
    withCredentials([string(credentialsId: 'bobcrew-ui-token', variable: 'BOBCREW_CI_UI_TOKEN')]) {
      sh '''
        /opt/bobcrew-ci/bin/bobcrew-ci --config-dir /var/lib/jenkins/bobcrew \
          --prompt-file ci/bob-task.md --role developer --ui-host "$NODE_NAME.example.com" \
          --input build=$WORKSPACE/target --timeout 2h --output-dir "$WORKSPACE/bobcrew"
      '''
    }
  }
  post {
    always { archiveArtifacts artifacts: 'bobcrew/events.ndjson, bobcrew/logs/**, bobcrew/archive/**', allowEmptyArchive: true }
  }
}
```

Each run's containers carry an instance id of their own (`ci-<random>`): a launcher killed with `kill -9` leaves
its server, UI and container running, which Jenkins' process tree killer usually ends; a container left over can
be found by its `bobcrew.managed=true` label. Inputs need the Docker daemon on the same machine as the launcher.

## Server configuration

Set as environment variables, or as the Spring properties in
[`application.yml`](bobcrew-server/src/main/resources/application.yml).

| Variable | Default | Meaning |
|---|---|---|
| `BOBCREW_PORT` | `8443` | HTTPS port |
| `BOBCREW_TLS_CERT`, `BOBCREW_TLS_KEY` | `file:certs/server.crt`, `file:certs/server.key` | PEM certificate (chain) and private key |
| `BOBCREW_OIDC_ISSUER_URI` | none | The Keycloak realm whose tokens are accepted, exactly as its tokens' issuer (`https://kc-host:8543/realms/bobcrew`); the server fetches its keys from there |
| `BOBCREW_OIDC_CA_FILE` | none | PEM certificates to trust for Keycloak's HTTPS instead of the JDK's (a private CA) |
| `BOBCREW_OIDC_USERNAME_CLAIM` | `preferred_username` | The claim with the user name |
| `BOBCREW_OIDC_ACCESS_ROLE`, `BOBCREW_OIDC_ADMIN_ROLE` | `bobcrew-user`, `bobcrew-admin` | The realm roles that let a user in (empty: everyone the realm accepts), and that make an admin |
| `BOBCREW_JWT_SECRET_FILE` | none | File with the HS256 secret (at least 32 bytes) of the tokens made with `issue-token`; without it, those are refused. This or `BOBCREW_OIDC_ISSUER_URI` is required |
| `BOBCREW_REVOKED_JTI_FILE` | none | File listing revoked token ids, one per line |
| `BOBCREW_FILE_DOWNLOADS_ENABLED` | `false` | Whether clients may download files from a session's workspace |
| `BOBCREW_CONTEXT_WINDOW` | `270000` | The context window, in tokens, a session's cost line measures against unless the session was created with its own |
| `BOBCREW_FILE_UPLOADS_ENABLED` | `true` | Whether clients may upload files into a session's workspace |
| `BOBCREW_MAX_UPLOAD_SIZE` | `200MB` | Largest file a client may upload |
| `BOBCREW_AGENT_COMMAND` | `bob,acp,--trust,--accept-license,--disable-mcp,--disable-subagents` | The command run in each container, comma separated |
| `BOB_API_KEY` | none | The Bob API key of sessions created without one of their own ([API keys](#api-keys)): passed to the container as `BOB_API_KEY` and `BOBSHELL_API_KEY` |
| `DOCKER_HOST` | `unix:///var/run/docker.sock` | The Docker daemon |
| `BOBCREW_DOCKER_API_VERSION` | `1.44` | Docker Engine API version (Docker 29 needs 1.44 or newer) |
| `BOBCREW_DEFAULT_IMAGE` | `bobcrew/bob-base:latest` | Image for sessions whose role names none |
| `BOBCREW_ALLOWED_IMAGES` | `bobcrew/*` | Images a session may name, comma separated; `*` matches anything. The default image is always allowed |
| `BOBCREW_DOCKER_NETWORK` | `bobcrew` | The sessions' Docker network, created if missing ([Security](#security)) |
| `BOBCREW_ADMIN_USERS` | none | Users (user names, comma separated) who may see, use, share and close every session, besides those with the admin role |
| `BOBCREW_MAX_SESSIONS_PER_USER` | `4` | Most open sessions one user may have (`0`: only `bobcrew.max-sessions` applies) |
| `BOBCREW_INSTANCE_ID` | `default` | Labels this server's containers; servers sharing a Docker daemon need different ids |
| `BOBCREW_ALLOWED_CAPABILITIES` | none | [Capabilities](#capabilities-docker-and-virtual-machines) sessions may ask for: `docker`, `libvirt`, comma separated (their users can become root on the server) |
| `BOBCREW_MEMORY_LIMIT`, `BOBCREW_CPUS` | `8GB`, `0` (no limit) | Limits for sessions that ask for none ([Resources](#resources)) |
| `BOBCREW_MAX_MEMORY`, `BOBCREW_MAX_CPUS` | `0` (no cap) | The most a session may ask for |
| `BOBCREW_CEILING_MEMORY`, `BOBCREW_CEILING_CPUS` | the Docker host's | The most a user's own limits from Keycloak can give a session |
| `BOBCREW_PIDS_LIMIT` | `4096` | Most processes per container (`0`: no limit) |
| `BOBCREW_ARCHIVE_DIR` | `archive` | Where [archived sessions](#archiving-a-session) are kept, relative to the server's working directory |
| `BOBCREW_MAX_ARCHIVES_PER_USER` | `100` | Most archived sessions one user may keep (`0`: no limit) |
| `BOBCREW_PERMISSIONS_AUTO_APPROVE` | `false` | Approve every permission request at once ("always allow", else "allow once"), recorded as automatic. For unattended runs only ([CI mode](#ci-mode-one-session-for-a-ci-job) sets it) |
| `BOBCREW_ALLOWED_MOUNTS` | none | Host directories, comma separated, that sessions may mount read-only as `inputs` (at `/opt/inputs/<name>`), relabelled for SELinux; system and home directories are refused |

Further properties: `bobcrew.max-sessions` (8), `bobcrew.request-timeout` (`BOBCREW_REQUEST_TIMEOUT`, 2m: how
long the agent may take to start a session or answer other short requests; Bob's waits for its gateway, which at
times takes a minute),
`bobcrew.prompt-timeout` (`BOBCREW_PROMPT_TIMEOUT`; none by default: a turn lasts until it ends or someone
stops it; when set and passed, the agent is asked to stop and the session says so), `bobcrew.permission-timeout` (2m), `bobcrew.idle-timeout` (12h),
`bobcrew.event-buffer-size` (5000), and per container `bobcrew.docker.user` (`1000:1000`, never root),
`bobcrew.docker.stop-timeout` (5s), `bobcrew.docker.max-env-vars`
(32), `bobcrew.docker.max-env-value-length` (32768); for repositories, `bobcrew.git.clone-timeout` (10m) and
`bobcrew.git.allowed-schemes` (`https`); for [wake-ups](#wake-ups-coming-back-to-something-later),
`bobcrew.wakeups.enabled` (`BOBCREW_WAKEUPS_ENABLED`, true), `max-per-session` (5), `min-interval` (1m),
`max-duration` (`BOBCREW_WAKEUP_MAX_DURATION`, 24h) and `check-timeout` (2m).

**Containers.** Each session's container is created with the labels `bobcrew.managed=true`,
`bobcrew.instance=<instance id>`, `bobcrew.session` and `bobcrew.owner`. When the server starts, and when
it stops, it removes every container with its instance id, so a server killed with `kill -9` leaves
nothing behind once restarted. The containers get Docker's init process, no capabilities,
`no-new-privileges`, the resource limits that apply, and no mounts but the read-only inputs a server allows
(`BOBCREW_ALLOWED_MOUNTS`, none by default). Sessions with capabilities are the exception, described above; their
containers also carry `bobcrew.capabilities`, and can have no inputs.

Notes on Bob:

- `--trust` is on by default because Bob refuses to create a session in a workspace it does not
  trust. `--auto-approve` is deliberately not on: tool calls ask for permission in the UI, and a
  request nobody answers within the permission timeout is rejected, unless `BOBCREW_PERMISSIONS_AUTO_APPROVE`
  (CI mode) has the server approve them itself.
- Without an API key (the session's own or the server's) Bob answers "Authentication required" and the
  session is not created.
- The container's environment is the image's, plus the API key, `BOBCREW_SESSION_ID`, `BOBCREW_SECRETS_DIR`
  and the API's `env` (which the UI never sends). Secrets are files, not variables. Nothing comes from the
  server's own environment.

## Security

- **Transport**: the server speaks HTTPS only. The UI app always verifies the certificate and host
  name; `ca-file` adds a private CA.
- **Tokens**: the server accepts tokens from two issuers, each when configured, and a token's issuer
  decides how it is checked (an HS256 token claiming Keycloak's issuer is refused).
  - Keycloak's: RS256, checked with the realm's published keys (fetched on first use, so the server starts
    while Keycloak is down; rotated keys are picked up), expiry, issuer, and audience `bobcrew-api` (which the
    realm's `bobcrew-ui` client adds; tokens Keycloak makes for other clients are refused). They last 5
    minutes; the UI refreshes them while Keycloak's session lasts (2 hours idle, 10 at most). Disabling a
    user in Keycloak stops them within those 5 minutes.
  - `issue-token`'s: HS256 JWTs with subject (the user name), expiry, issuer, audience and id. Issuing one
    needs the secret file, so it is done on the server machine. To revoke a token, add its `jti` to the
    revocation file (it is re-read when it changes); to revoke all, replace the secret and restart.
- **Authorization**: with Keycloak, a user without the `bobcrew-user` role gets 403 for everything; roles also
  make admins and allow capabilities, and attributes set limits ([Users and login](#users-and-login-keycloak)).
  Roles can only narrow what the server allows (`BOBCREW_ALLOWED_CAPABILITIES`, the ceilings).
- **Users and sessions**: a session belongs to the user who created it, and nobody else can see it (it
  answers 404) until its owner shares it with them by name (**Share** in the UI, `PUT
  /sessions/{id}/sharing` in the API). Users it is shared with can do everything with it except close it and
  change who it is shared with; that includes prompting the agent, answering its permission requests and
  having it reveal the secrets the session was given, so share only with people who may have those. When a
  sharing is withdrawn, that user's event stream ends at once. Users named in `BOBCREW_ADMIN_USERS` may do
  everything with every session. Prompts, permission answers and sharing changes record who made them.
- **Isolation**: each session is a container with no host directories, no host environment, a
  non-root user, no capabilities and resource limits. The workspace, `/opt/workspace`, lives and dies
  with the container. Sessions can open outgoing connections (the agent needs to reach its model API) but not
  one another: they join their own network (`bobcrew` by default), which the server creates at startup with
  inter-container traffic off (`com.docker.network.bridge.enable_icc=false`). Docker's built-in `bridge`,
  `host` and `none` networks are refused; a network that exists already is used as it is, with a warning in
  the log if containers on it can reach one another. Containers can still reach the Docker host and the
  networks it can reach, cloud metadata services included; block those on the host, for example
  `iptables -I DOCKER-USER -i br-$(docker network inspect -f '{{.Id}}' bobcrew | cut -c1-12) -d 169.254.169.254 -j DROP`,
  and the same for private address ranges the sessions have no business reaching. Sessions with [capabilities](#capabilities-docker-and-virtual-machines), off by default, give
  this up: their users can become root on the server.
- **Inputs**: the one kind of host directory a container can get, and only under `BOBCREW_ALLOWED_MOUNTS` (none by
  default; CI mode's `--input`): always read-only, compared after symbolic links are resolved (a link out of an
  allowed directory is refused), never for sessions with capabilities (root in a privileged container could mount
  them again read-write). Their host paths are not in the session's details or events, only their names and
  `/opt/inputs/<name>`. They are relabelled for SELinux (`:z`), so system directories, `/home`, the server user's
  home and directories containing them are refused as allowed ones.
- **Images**: never pulled, and limited to `BOBCREW_ALLOWED_IMAGES` (by default `bobcrew/*`, plus the default
  image). The server checks this itself, since anyone with a token can call the API without the UI's roles: a
  client naming an image not on the list gets 403, one that is on it but not on the Docker host gets 400.
- **Quotas**: at most `bobcrew.max-sessions` open sessions in all and `BOBCREW_MAX_SESSIONS_PER_USER` per
  user (429 beyond either), each with the memory and process limits of [Resources](#resources), so that one
  user or one runaway session cannot take the machine from everyone else.
- **Environment variables**: a client may set at most 32, with plain names; `BOB_API_KEY`,
  `BOBSHELL_API_KEY`, `PATH`, `HOME`, `USER`, `LOGNAME`, `SHELL`, `HOSTNAME`, `BOBCREW_*` and `LD_*` are refused.
  Their values are never logged or returned (only the names are logged). The UI does not use them.
- **Secrets**: up to 32 (`[A-Za-z_][A-Za-z0-9_]*` names, values up to 32768 characters), written after the
  container starts into the tmpfs `/run/bobcrew/secrets`, one file each, mode 400 and owned by the session's
  user, through an exec's standard input (never a command line). They are not in the container's environment,
  so they do not show in `docker inspect`, in `/proc/*/environ`, or in what the agent's tools inherit, and the
  server forgets the values once written; they live in memory and go with the container. Only their names are
  logged and returned (`secrets` in the session's details). This does not hide them from the agent, which can
  read the files: anyone who can use a session (its owner, the users it is shared with, admins) can ask the
  agent for them. The UI's values come from `~/.bobcrew/secrets.json`, never from its environment. The owner
  (or an admin) can replace the values of a running session's secrets, the same way and with the same care:
  the agent runs as the same user by then, so each file is written under a fresh temporary name and renamed
  over whatever is at its place, never through a link the agent left there.
- **Archives**: transcripts kept on the server's disk hold whatever the agent printed (a secret it was asked to
  show, for one), so they are the server's user's alone (directories 700, files 600), and readable through the API
  only by those who could use the session, as above. An id from a request names a file only if it is a session id
  the server could have made (a UUID, as it writes them); other directories and symbolic links are ignored.
- **File downloads**: the path must stay inside `/opt/workspace`, and only regular files are served, so
  a symbolic link cannot lead elsewhere in the container.
- **File uploads**: the path must stay inside `/opt/workspace`; the file is written by the session's
  user (not by Docker as root), and a symbolic link or a directory at the target is refused.
- **Repositories**: `https://` only (the allowed schemes are a setting), no credentials, query or fragment in
  the URL, a plain branch name; both go to `git` as separate arguments after `--`, never through a shell.
  The UI's page may name one in place of the role's (its user chooses what to clone); the UI app checks it as
  it checks a role's, and the server checks it again.
- **User profile files**: paths relative to `/home/bob`, checked by the server (no `..`, `.`, empty segments,
  backslashes, colons or control characters; not under `.bobcrew/`; no file where another needs a directory),
  and written by the session's user through an exec's standard input, each via a temporary file then
  renamed. Only their paths are logged. The page cannot send them: the UI adds them from its own directory.
- **The API key**: the server's stays in its configuration and the containers' environment. A session's own
  ([API keys](#api-keys)) comes in the request that creates it and goes into that session's container
  environment only, because Bob reads its key from nowhere else: unlike a secret it shows in `docker inspect`
  on the server and in the environment of what the agent runs, as the server's key does. The server keeps no
  copy once the container is created. Neither is ever part of a response, an event or a log line (a session's
  details say only whether it has its own, `ownApiKey`). `BOB_API_KEY` and `BOBSHELL_API_KEY` are refused as
  names of secrets and of variables.
- **The UI app** acts with its user's token (configured, or from their Keycloak login), so it listens on
  `127.0.0.1` only and holds the token itself; no token reaches the browser's JavaScript. It refuses requests
  whose `Host` is not the loopback interface, requests from other origins, and changes without its
  `X-BobCrew` header, so that another web page open in the same browser cannot use it. The one exception is
  Keycloak sending the browser back to `/login/callback`, which only completes a login this UI started, once
  (`state`, PKCE). It is a public client: anyone who can use the machine's loopback interface while the user
  is logged in acts as them, as with a token file. It warns at startup if a token file can be read by other
  users of the machine, and refuses to listen anywhere but the loopback interface outside CI mode.
- **CI mode's UI** is the exception: it listens where `bobcrew-ci` says, over HTTPS only (it refuses to start
  without), answers only to the job's host name and the loopback names, and every request but the login page needs
  the job's login cookie or its token (`Authorization: Bearer`, the launcher's way in); the checks on origins and
  `X-BobCrew` stay. Only the launcher (the token) creates the session, and the UI adds the job's inputs itself.
  Anyone with the token acts as the job, whose agent runs with auto-approved permissions and the job's secrets.

## API

All under `/api`, with `Authorization: Bearer <token>`: 401 without a valid token, 403 for every request of a
Keycloak user without the access role.

| Request | Does |
|---|---|
| `GET /me` | The token's user (`user`), whether they are an admin (`admin`), where the token is from (`issuer`: `oidc` or `token`), the capabilities their sessions may ask for (`capabilities`), how many sessions they may have open (`maxSessions`; 0 for no limit of their own) and their caps on resources (`maxMemoryBytes`, `maxCpus`; null for none) |
| `GET /sessions` | The sessions the caller may use: their own, those shared with them (all of them for an admin) |
| `POST /sessions` `{"title": "...", "image": "...", "env": {"NAME": "value"}, "secrets": {"NAME": "value"}, "repository": {"url": "https://...", "branch": "main"}, "capabilities": ["docker"], "resources": {"memory": "8GB", "cpus": 2}, "userProfile": [{"path": ".gitconfig", "contentBase64": "...", "executable": false}], "apiKey": "...", "maxCost": 5, "contextWindow": 270000, "inputs": [{"name": "data", "source": "/srv/ci/data"}]}` | Creates a session and starts its agent in a new container, after cloning `repository` (shallow; `branch` optional) into `/opt/workspace/<name>`; all fields optional (`image` defaults to the server's default image). `maxCost` is Bob's cost limit per task in Bobcoins (none, or 0: no limit), `contextWindow` what `usage` measures against (1000 to 10000000; default `bobcrew.context-window`); the session's details show both as `agentSettings`. `secrets` become files in `/run/bobcrew/secrets`, `env` environment variables, `apiKey` the Bob API key of this session's agent in place of the server's ([API keys](#api-keys)), `userProfile` files under `/home/bob` ([User profile files](#user-profile-files)), `inputs` host directories
mounted read-only at `/opt/inputs/<name>` (only under `BOBCREW_ALLOWED_MOUNTS`: 403 otherwise). 400 if the image is not on the server, a variable, secret or user profile file is refused, or the repository is refused or cannot be cloned, a capability is unknown or a resource request is invalid or above the user's cap; 403 for a capability the user may not use |
| `GET /sessions/{id}` | One session: `id`, `owner`, `sharedWith`, `title`, `image`, `containerId`, `secrets` (names), `ownApiKey` (whether it runs with a key of its own rather than the server's), `repository` (`url`, `branch`, `directory`, or null), `inputs` (`name`, `path` in the container), `capabilities`, `resources` (`memoryBytes`, `cpus`; null for no limit), `status`, `agent`, `currentMode`, `modes`, `createdAt`, `updatedAt`, `lastSeq` |
| `DELETE /sessions/{id}` | Closes it and removes its container; with `?archive=true` its details and events are kept first ([Archiving](#archiving-a-session)). Owner or admin only (403 for users it is shared with); with `archive`, 409 when the owner keeps as many archived sessions as they may, and the session stays open |
| `GET /archives` | The archived sessions the caller may read, newest first: each session's details as when it closed, plus `archivedAt`, `archivedBy`, `eventCount` and `resumable` (whether it can be resumed) |
| `GET /archives/{id}` | One of them (404 if there is none or the caller may not read it) |
| `GET /archives/{id}/events` | Its events, a JSON array of what the event stream sent |
| `GET /archives/{id}/agent-export` | The agent's export of its task when it was archived, as `GET /sessions/{id}/agent-export` answers (404 if the agent gave none) |
| `DELETE /archives/{id}` | Deletes it for good. Owner or admin only (403 for users it was shared with) |
| `POST /archives/{id}/resume` `{"secrets": {"NAME": "value"}, "apiKey": "...", "userProfile": [...]}` | Opens it again, with the same id, in a new container, and resumes its agent's task ([Resuming](#resuming-a-session)); the archive is deleted once it runs. Answers 201 with the session. Owner or admin only (403 for users it was shared with); 409 if the archive has no agent record (`resumable` false in its details) or the session is open already, 429 when the user has as many sessions open as they may (the archive stays), and as for `POST /sessions` |
| `POST /sessions/{id}/restart` `{"secrets": {"NAME": "value"}}` | Starts a failed session's agent again in its container and resumes its task, with the session's secrets given again (only names it has). Owner or admin only; 409 if the session is not failed or its container is gone |
| `PUT /sessions/{id}/sharing` `{"users": ["bob", "carol"]}` | Shares the session with exactly these users (`[]`: nobody else), and records a `shared` event. Owner or admin only (403 for users it is shared with); at most 50 names |
| `PUT /sessions/{id}/secrets` `{"secrets": {"NAME": "value"}}` | Replaces the values of secrets the session was created with, in the running container, runs the image's setup again, and records a `secrets_refreshed` event. Owner or admin only (403 for users it is shared with); 400 for a secret the session does not have, 409 if the session is not open |
| `PUT /sessions/{id}/userprofile` (no body) | Writes updated user profile files into `/home/bob` of the running container (re-read from `~/.bobcrew/user-profile/` by the UI), replacing any file already there, and records a `user_profile_refreshed` event. Owner or admin only (403 for users it is shared with); 409 if the session is not open |
| `GET /sessions/{id}/file?path=<path>` | Downloads a regular file from the session's workspace; `path` is relative to `/opt/workspace` or absolute inside it, `file://` allowed (403 if downloads are disabled) |
| `PUT /sessions/{id}/files?path=<path>` (the file as the body) | Writes a file into the workspace, creating directories and replacing a file there; `path` as for downloads. Answers 201 `{"path", "size"}`; 400 for a path outside the workspace, a link or a directory, 413 if too large, 403 if uploads are disabled |
| `GET /sessions/{id}/metrics` | A snapshot of the container: `state`, `startedAt`, `uptimeSeconds`, `cpuPercent` (100 = one core), `memoryUsageBytes`, `memoryLimitBytes`, `pids`, `networkRxBytes`, `networkTxBytes`, `blockReadBytes`, `blockWriteBytes`. Docker samples for a second or two |
| `POST /sessions/{id}/prompt` `{"text": "..."}` | Starts a turn; progress arrives as events |
| `POST /sessions/{id}/cancel` | Stops the running turn. When idle it still sends the agent `session/cancel`, for work it started that outlives the turn (Bob can end a turn while a command it started goes on) |
| `POST /sessions/{id}/clear` `{"wipeWorkspace": true}` | Starts the conversation over (a fresh agent session in the same container, earlier events forgotten); the session stays open. Deletes everything in the workspace unless `wipeWorkspace` is `false` (the body is optional). Only when idle (409 otherwise) |
| `GET /sessions/{id}/usage` | Asks the agent, now, what the session cost: `{"cost", "contextTokens", "contextWindow", "maxCost", "tasks", "tasksMissing"}`. `cost` sums the session's Bob tasks (`tasksMissing` of them could not be reported); `contextTokens` is the current task's. Nothing is recorded. 409 if the agent does not report costs (no Bob task export) or the session is not open |
| `POST /sessions/{id}/compact` `{"instructions": "..."}` | Compacts the conversation: an agent that offers `/compact` (Bob Shell 2.2.0) is sent it, as a turn between `compacting` and `compacted`, and keeps its task; otherwise the agent writes a summary (a turn, streamed as events between `compacting` and `compacted`), then goes on from it in a new agent session; the transcript stays. The body is optional. Answers 202; only when idle (409 otherwise). If the summary is stopped or fails, an `error` event says so and nothing changes |
| `GET /sessions/{id}/wakeups` | The session's pending [wake-ups](#wake-ups-coming-back-to-something-later), oldest first: `[{"id", "kind" (ONCE, REPEAT or UNTIL), "message", "everySeconds", "until", "createdAt", "deadline", "nextAt", "fired"}]` |
| `DELETE /sessions/{id}/wakeups/{wakeupId}` | Cancels a wake-up (204; 404 if there is none) |
| `GET /sessions/{id}/agent-export` | The agent's own export of the conversation, as Bob Shell's `/export json` writes it: `{"version", "exportedAt", "workspace", "tasks": [{"task", "messages"}]}`, every Bob task the session has had, oldest first. Asked of the agent now (409 if it has no task export) |
| `POST /sessions/{id}/mode` `{"modeId": "..."}` | Switches the agent's mode |
| `POST /sessions/{id}/permissions` `{"toolCallId": "...", "optionId": "..."}` | Answers a permission request (the tool call id is in the body because agents' ids can contain `/`) |
| `GET /sessions/{id}/events?after=<seq>` | Server-Sent Events: the session's events after `seq`, then new ones |

The UI app answers some paths itself, without contacting a server: `GET /api/login` (`{"enabled", "loggedIn"}`:
whether it logs its user in with Keycloak, and whether someone is), `/login`, `/login/callback` and `/logout`
(the login's redirects; the callback answers a page that moves on to `/` by itself, since a redirect from it
would carry Keycloak's cross-site origin and be refused), and `GET /api/roles` (`[{"id", "name",
"description", "image", "secrets", "repository", "branch", "capabilities", "memory", "cpus"}]`, `secrets` being names only) and `GET /api/roles/{id}` (adds
`prompt` and the raw `manifest`; 404 if there is no such role), and `GET /api/ci` (`{"enabled"}`: whether it
runs in [CI mode](#ci-mode-one-session-for-a-ci-job)) and, in CI mode, `POST /api/ci/login` (`{"token"}`: a login
cookie for the job's token). It also rewrites `POST /api/sessions`: the page
sends `{"title", "role", "repository", "capabilities", "resources", "maxCost", "contextWindow"}`, and the server receives the role's `image`, `secrets` (values from
`~/.bobcrew/secrets.json`), the file's `BOB_API_KEY` as `apiKey` when it has one, and `userProfile` (files from `~/.bobcrew/user-profile/`), the page's `repository` (`{"url", "branch"}`, or null for none) or else the role's, the page's capabilities (a list, possibly empty) or else the role's, and the page's resources or else the role's (header
`X-BobCrew-Missing-Secrets` lists the secrets the file does not have; the page may not send `image`, `env`,
`secrets`, `apiKey`, `userProfile` or `inputs` itself). It rewrites `PUT /api/sessions/{id}/secrets` too: the page sends
nothing, and the server receives the values the secrets file has now for the session's secrets (the same header
lists those it lacks). It also rewrites `PUT /api/sessions/{id}/userprofile`: the page sends nothing, and the
server receives the files from `~/.bobcrew/user-profile/` (the same files sent at session creation). Uploads are streamed through it; other request
bodies are limited to 2 MB.

Each event is `{"seq", "time", "type", "user", "data"}`. Types: `update` (`data` is the ACP
`session/update` as the agent sent it), `user_prompt`, `permission_request`,
`permission_resolved` (`data.optionId`, `data.timedOut`, and `data.auto` when the server approved it itself), `turn_end`, `status`, `error`, `cleared` (the session was cleared: the server dropped all earlier events, and a client shows an empty transcript from here; `data.workspaceWiped` says whether the files went too), `file_uploaded` (`user` uploaded `data.path`, `data.size` bytes), `repository_cloned` (`data.url`, `data.branch`, `data.path`), `inputs_mounted` (the session's read-only inputs: `data.inputs`, each `name` and `path`), `shared` (`user` shared the session with
`data.users`, the whole new list), `secrets_refreshed` (`user` replaced the values of the secrets `data.names`), `user_profile_refreshed` (`user` re-sent `data.count` user profile files), `resumed` (`user` started the agent again: `data.from` is `crash` or `archive`), `compacting` (`user` asked for a compaction, with `data.instructions` if any; the agent's summary follows as a turn, without a `user_prompt`), `compacted` (the agent goes on from that summary in a new session, or in its own task with `data.sameTask` when it compacted by itself), `wakeup` (the server started a turn the agent asked for with `bobcrew-wakeup`, in place of a `user_prompt`: `data.id`, `data.text` (what the agent was sent) and `data.reason`, `time`, `condition` or `deadline`), `wakeups` (the pending wake-ups changed: `data.wakeups`, the whole list as `GET .../wakeups` answers it; `user` when a user cancelled one). The server keeps the last 5000 events of a
session, so a client can reconnect with `after` (or `Last-Event-ID`) and miss nothing.

## Not in this version

One process on one machine, by design. A later version can split it into workers (which own the
agent containers), stateless coordinators and a small metadata store; `SessionManager` is the seam
for that. Also not done yet: renewing GitHub tokens without a person (a GitHub App whose
8-hour user tokens the UI would refresh and send to its sessions), cloning over ssh, re-cloning after a wipe,
resuming the sessions of a server that restarted, workspaces that outlive their
session or are shared between sessions, pulling images, team budgets (Bob's gateway has them, outside ACP), per-session network policies, metrics history,
capabilities without a privileged container (with a runtime such as Sysbox), a UI shared by many users (each
runs their own), Keycloak with PostgreSQL in the scripts.

## License

Apache License 2.0, see [LICENSE](LICENSE).
