# Sourced by bobcrew-entrypoint: Bob Shell's own defaults for a session, in $HOME/.bob/settings/settings.json.
#
# session.maxTurns: Bob Shell stops a task after 100 agentic turns by default, which long jobs in a session
# reach. A session has no use for that limit (the user is there to stop it, and the container's resources are
# limited anyway), so it is switched off (0 = unlimited) unless the settings file, which a user may bring with
# the user profile files, already says something.
#
# session.maxCost: the cost limit of each task, in Bobcoins, when the session was created with one (the server
# passes it as BOBCREW_MAX_COST). It replaces what the settings file says, since the user asked for it for this
# session. Without it, Bob's default (0 = no limit) or the file's value stays.
#
# approval.outsideWorkspaceAllowed and the "read" group's enableOutsideWorkspace: set when the session has
# read-only inputs (the server passes BOBCREW_INPUTS_DIR, /opt/inputs), since Bob's file tools refuse any path
# outside the workspace without both. Only reading is opened: the other groups keep what the file says.
#
# Nothing is printed: stdout carries ACP.

bobcrew_settings="$HOME/.bob/settings/settings.json"
if command -v jq >/dev/null 2>&1; then
  mkdir -p "$HOME/.bob/settings" 2>/dev/null || true
  [ -s "$bobcrew_settings" ] || echo '{}' > "$bobcrew_settings" 2>/dev/null || true
  bobcrew_tmp="$(mktemp "$bobcrew_settings.XXXXXX" 2>/dev/null)" || bobcrew_tmp=""
  if [ -n "$bobcrew_tmp" ]; then
    # a number only: anything else in BOBCREW_MAX_COST is ignored
    if jq --arg maxCost "${BOBCREW_MAX_COST:-}" --arg inputs "${BOBCREW_INPUTS_DIR:-}" '
          (if .session.maxTurns == null then .session.maxTurns = 0 else . end)
          | (if ($maxCost | test("^[0-9]+(\\.[0-9]+)?$")) then .session.maxCost = ($maxCost | tonumber) else . end)
          | (if $inputs != "" then
               .approval.outsideWorkspaceAllowed = true
               | .approval.permissionOptions = ((.approval.permissionOptions // [])
                   | if any(.[]; .groupId == "read")
                     then map(if .groupId == "read" then .enableOutsideWorkspace = true else . end)
                     else . + [{"groupId": "read", "enableOutsideWorkspace": true}] end)
             else . end)
        ' "$bobcrew_settings" > "$bobcrew_tmp" 2>/dev/null; then
      mv -f "$bobcrew_tmp" "$bobcrew_settings" 2>/dev/null || rm -f "$bobcrew_tmp"
    else
      rm -f "$bobcrew_tmp"
    fi
  fi
  unset bobcrew_tmp
fi
unset bobcrew_settings
