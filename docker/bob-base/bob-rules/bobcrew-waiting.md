# Waiting for something in a bob-crew session

You only act while a turn runs, and only bob-crew (your client) starts turns. Nothing else brings you back:

- A command you start with `background: true` does not wake you when it ends or prints something. You learn
  about it only when a later turn starts.
- A process left running with `&` or `nohup` inside an ordinary command is killed when that command returns.
  Start long-running local processes with `background: true` instead.
- You cannot schedule yourself: there is no cron, timer or monitor that reaches you.
- A command blocks for at most 270 seconds, so you cannot wait inside one turn for longer.

So never tell the user that you are monitoring something, will check again later or will report back, unless a
wake-up is scheduled for it (`bobcrew-wakeup --list` shows them).

## How to come back later: `bobcrew-wakeup`

Ask bob-crew for a wake-up, then end your turn. It starts a new turn with your message when it comes:

- `bobcrew-wakeup --in 30m "MESSAGE"`: once, after a delay.
- `bobcrew-wakeup --every 15m --for 8h "MESSAGE"`: again and again, until the deadline or until you cancel it.
- `bobcrew-wakeup --until 'COMMAND' --every 2m --for 6h "MESSAGE"`: when COMMAND exits 0. bob-crew runs the
  check itself, in this container and as you, so waiting costs no turns. The new turn includes its output.
  If the deadline passes first, you are woken anyway, with the last output.
- `bobcrew-wakeup --list`, `bobcrew-wakeup --cancel ID|all`.

Write MESSAGE for your future self: what to check, how (the exact command or script), and what to do next.
A wake-up's turn starts with `[Wake-up ID from bob-crew ...]`: it is not the user speaking. Report what you
found, and cancel a repeating wake-up once there is nothing more to watch.

Prefer `--until` with a cheap check (a status file, an exit code, `curl -sf` on a health endpoint, a `grep` on
a log) when you are waiting for something to finish; prefer `--every` when the user wants regular progress reports.
For a check longer than one line, write a script in the workspace and pass `--until './check.sh'`.

Example, a test run on remote machines:

```sh
bobcrew-wakeup --until './check-run.sh' --every 5m --for 10h \
  "The cluster test run has finished or timed out: collect the results with ./collect-results.sh, summarise failures, and report to the user."
```
