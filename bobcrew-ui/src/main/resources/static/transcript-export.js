'use strict';

// Helpers for turning ACP content into text, and the "export transcript" feature: a session's
// events become one standalone HTML page, gzipped, which the browser downloads.
//
// The page is built as a string, so every piece of text from the agent or from other users goes
// through esc() on its way in. The exported file also carries a Content-Security-Policy that
// forbids scripts and any network access, so it stays inert even if something slipped through.

function textOf(content) {
  if (!content) return '';
  if (content.type === 'text') return content.text || '';
  if (content.type === 'resource_link') return `[${content.name || content.uri || 'resource'}]`;
  return `[${content.type || 'content'}]`;
}

// The text of a tool call's output, or null when the update carries none.
function toolOutput(update) {
  if (!update.content || !update.content.length) return null;
  return update.content.map((item) => {
    if (item.type === 'diff') return `--- ${item.path}\n${item.newText || ''}`;
    if (item.type === 'terminal') return `[terminal ${item.terminalId}]`;
    return textOf(item.content);
  }).join('\n');
}

// The text of a box made of several parts (a tool call's title, input and output; a plan's entries), as the
// page's copy buttons put it on the clipboard: the parts that have text, a blank line between them.
function joinParts(parts) {
  return parts
    .filter((part) => part !== null && part !== undefined && String(part).trim() !== '')
    .map((part) => String(part).replace(/\s+$/, ''))
    .join('\n\n');
}

// The text of the last prompt that `user` sent, or null: what the up arrow brings back into an empty input box.
function lastPromptOf(events, user) {
  for (let i = events.length - 1; i >= 0; i--) {
    const event = events[i];
    if (event.type === 'user_prompt' && event.user === user && event.data && event.data.text) return event.data.text;
  }
  return null;
}

function esc(value) {
  return String(value === undefined || value === null ? '' : value)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

// Class names come from agent data (a tool status, a plan entry status): keep letters, digits,
// underscore and dash only.
function cssToken(value) {
  return String(value === undefined || value === null ? '' : value).replace(/[^A-Za-z0-9_-]/g, '');
}

function formatTime(time) {
  const date = new Date(time);
  return Number.isNaN(date.getTime()) ? '' : date.toISOString().slice(0, 16).replace('T', ' ') + ' UTC';
}

// A box's tooltip in the exported page: when its event happened, to the second, in UTC (the file is read elsewhere).
function formatTimeFull(time) {
  const date = new Date(time);
  return Number.isNaN(date.getTime()) ? '' : date.toISOString().slice(0, 19).replace('T', ' ') + ' UTC';
}

// How long ago something was, for the live page's tooltips: "just now", "5 min ago", "2 h 5 min ago", "3 d 4 h ago".
function ageText(milliseconds) {
  const seconds = Math.floor(milliseconds / 1000);
  if (!(seconds >= 5)) return 'just now';
  if (seconds < 60) return `${seconds} s ago`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes} min ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} h ${minutes % 60} min ago`;
  return `${Math.floor(hours / 24)} d ${hours % 24} h ago`;
}

// The live page's tooltip for a box: its event's time in the browser's time zone, and how long ago that was.
function timeTitle(time, now) {
  const date = new Date(time);
  if (Number.isNaN(date.getTime())) return '';
  return `${date.toLocaleString()} · ${ageText(now - date.getTime())}`;
}

const TRANSCRIPT_CSS = `
:root { --bg:#f6f7f9; --panel:#fff; --border:#d9dde3; --text:#1c2430; --muted:#667085; --user:#e5efff;
  --thought:#f1f1f4; --ok:#1a7f4b; --warn:#b25e09; --bad:#c0352b;
  --mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; }
@media (prefers-color-scheme: dark) {
  :root { --bg:#14171c; --panel:#1c2027; --border:#2f3540; --text:#e6e9ee; --muted:#98a2b3; --user:#1f2f4d;
    --thought:#23272f; --ok:#4cc38a; --warn:#f0a44b; --bad:#ff7b72; }
}
* { box-sizing: border-box; }
body { margin: 0; background: var(--bg); color: var(--text); font: 15px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; }
main { max-width: 900px; margin: 0 auto; padding: 24px 16px 48px; display: flex; flex-direction: column; gap: 10px; }
header { border-bottom: 1px solid var(--border); padding-bottom: 12px; margin-bottom: 8px; }
h1 { font-size: 20px; margin: 0 0 4px; }
.meta { color: var(--muted); font-size: 13px; margin: 0; overflow-wrap: anywhere; }
.msg { max-width: 92%; padding: 9px 13px; border-radius: 10px; white-space: pre-wrap; overflow-wrap: anywhere; }
.code-block { margin: 6px 0; border: 1px solid var(--border); border-radius: 6px; background: var(--bg); white-space: normal; }
.code-header { padding: 2px 10px; border-bottom: 1px solid var(--border); font: 11px monospace; color: var(--muted); }
.code-block pre { margin: 0; padding: 8px 10px; overflow-x: auto; font: 12px/1.45 monospace; white-space: pre; }
.msg.user { align-self: flex-end; background: var(--user); }
.msg.agent { align-self: flex-start; background: var(--panel); border: 1px solid var(--border); }
.msg.thought { align-self: flex-start; background: var(--thought); color: var(--muted); font-size: 13px; font-style: italic; }
.msg.error { align-self: flex-start; border: 1px solid var(--bad); color: var(--bad); }
.msg .who { display: block; font-size: 11px; color: var(--muted); font-style: normal; }
.card { align-self: flex-start; max-width: 92%; border: 1px solid var(--border); border-radius: 8px; background: var(--panel); padding: 8px 12px; font-size: 14px; }
.card .head { display: flex; gap: 8px; align-items: center; }
.card .title { font-weight: 600; overflow-wrap: anywhere; }
.card pre { margin: 6px 0 0; padding: 8px; background: var(--bg); border-radius: 6px; font: 12px/1.45 var(--mono); white-space: pre-wrap; overflow-wrap: anywhere; }
.card.permission { border-color: var(--warn); }
.card.permission .result, .card.permission .options { margin-top: 6px; color: var(--muted); font-size: 13px; }
.card.plan ol { margin: 6px 0 0; padding-left: 20px; }
.card.plan li.completed { color: var(--muted); text-decoration: line-through; }
.card.plan li.in_progress { font-weight: 600; }
.status-pending, .status-in_progress { color: var(--warn); }
.status-completed { color: var(--ok); }
.status-failed { color: var(--bad); }
.divider { align-self: center; color: var(--muted); font-size: 12px; }
`;

// Replays the session's events into display items, the way the live page builds its cards: chunks
// of one kind join into one message, a tool call or plan is one card that later updates change.
// The one-line description of a file_uploaded, repository_cloned or inputs_mounted event; the page uses it too.
function workspaceEventText(event) {
  const data = event.data || {};
  if (event.type === 'file_uploaded') {
    const size = Number(data.size) || 0;
    const shown = size < 1024 ? `${size} B` : size < 1048576 ? `${(size / 1024).toFixed(1)} KiB`
      : `${(size / 1048576).toFixed(1)} MiB`;
    return `${event.user || 'someone'} uploaded ${data.path || '?'} (${shown})`;
  }
  if (event.type === 'repository_cloned') {
    return `cloned ${data.url || '?'}${data.branch ? ' (branch ' + data.branch + ')' : ''} into ${data.path || '?'}`;
  }
  if (event.type === 'inputs_mounted') {
    return `read-only inputs: ${(data.inputs || []).map((input) => input.path).join(', ')}`;
  }
  return '';
}

// The one-line description of a secrets_refreshed event: who replaced which of the session's secrets (names only).
function secretsRefreshedText(event) {
  const names = (event.data && Array.isArray(event.data.names)) ? event.data.names : [];
  return `${event.user || 'someone'} refreshed the session's secrets` + (names.length ? `: ${names.join(', ')}` : '');
}

// The one-line description of a resumed event: the session's agent was started again, after a crash or from the
// session's archive, and went on with its conversation.
function resumedText(event) {
  const from = event.data && event.data.from;
  const who = event.user || 'someone';
  if (from === 'crash') return `${who} restarted the session after its agent stopped; the conversation goes on`;
  if (from === 'archive') return `${who} resumed the session from its archive, in a new container`;
  return `${who} resumed the session`;
}

// What a wake-up's line says: which one, and why it came.
function wakeupText(event) {
  const data = event.data || {};
  const why = { time: 'its time came', condition: 'its condition succeeded', deadline: 'its deadline passed' }[data.reason];
  return `wake-up ${data.id || ''}${why ? ': ' + why : ''}`;
}

// One line about a pending wake-up, for the list above the transcript.
function wakeupSummary(wakeup) {
  const time = (instant) => (instant ? new Date(instant).toLocaleString() : '?');
  const every = wakeup.everySeconds ? formatSeconds(wakeup.everySeconds) : '';
  const when = wakeup.kind === 'ONCE' ? `once, at ${time(wakeup.nextAt)}`
    : wakeup.kind === 'REPEAT' ? `every ${every} until ${time(wakeup.deadline)}, next ${time(wakeup.nextAt)}`
      : `when \`${wakeup.until}\` succeeds (checked every ${every}, until ${time(wakeup.deadline)})`;
  return `⏰ ${wakeup.id}: ${when}: ${wakeup.message}`;
}

function formatSeconds(seconds) {
  for (const [unit, size] of [['d', 86400], ['h', 3600], ['m', 60]]) {
    if (seconds % size === 0) return seconds / size + unit;
  }
  return seconds + 's';
}

// The one-line description of a compacting event: who asked for the conversation to be compacted, and how. The
// agent's summary follows as its answer.
function compactingText(event) {
  const instructions = event.data && event.data.instructions;
  return `${event.user || 'someone'} asked to compact the conversation; the agent writes a summary`
    + (instructions ? ` (instructions: ${instructions})` : '');
}

// The one-line description of a compacted event: the agent goes on from the summary above, in a new session.
function compactedText(event) {
  const who = event.user || 'someone';
  return event.data && event.data.sameTask
    ? `conversation compacted by ${who}: the agent summarised it itself and goes on from its summary`
    : `conversation compacted by ${who}: the agent goes on from the summary above`;
}

// The marker for a turn_end event, shown for every turn, so that anything the agent sends later is visibly
// outside the turn; the page uses it too.
function turnEndText(stopReason) {
  if (stopReason === 'refusal') {
    // Bob Shell refuses a turn only when its cost limit (session.maxCost) is reached, and says nothing else
    return 'turn ended: refused (for Bob Shell, its cost limit, session.maxCost, is reached)';
  }
  return !stopReason || stopReason === 'end_turn' ? 'turn ended' : 'turn ended: ' + stopReason;
}

// What GET /sessions/{id}/usage answered, in a line: the cost so far and how full the context is.
function usageText(usage) {
  const thousands = (n) => (n >= 1000 ? Math.round(n / 1000) + 'k' : String(n));
  const cost = Number(usage.cost || 0);
  let text = `${cost.toFixed(cost < 10 ? 2 : 1)} Bobcoins`;
  if (usage.contextWindow > 0) {
    const percent = Math.round((100 * (usage.contextTokens || 0)) / usage.contextWindow);
    text += ` · context ${thousands(usage.contextTokens || 0)} / ${thousands(usage.contextWindow)} (${percent}%)`;
  }
  if (usage.maxCost) text += ` · limit ${usage.maxCost} per task`;
  if (usage.tasksMissing > 0) text += ` · ${usage.tasksMissing} of ${usage.tasks} tasks not counted`;
  return text;
}

// Bob Shell 2.2.0 and later report usage after each request to the model (usage_update): the cost of the current
// Bob task and how full its context is. A compaction starts a new task, so the cost of the one it ended is carried
// on (unless the agent compacted its own task, data.sameTask, whose cost goes on); a clear starts the count again,
// as it starts the transcript again. null until the agent has reported any.
function nextLiveUsage(usage, event) {
  const data = event.data || {};
  if (event.type === 'cleared') return null;
  if (event.type === 'compacted' && usage && !data.sameTask) return { ...usage, earlier: usage.earlier + usage.task, task: 0 };
  if (event.type !== 'update' || data.sessionUpdate !== 'usage_update') return usage;
  return {
    earlier: usage ? usage.earlier : 0,
    task: Number((data.cost && data.cost.amount) || 0),
    contextTokens: Number(data.used || 0),
    contextWindow: Number(data.size || 0),
  };
}

// The live figures as the Cost line shows them; settings are the session's agentSettings (maxCost, and the
// context window to measure against when the agent reports none).
function liveUsageText(usage, settings) {
  return usageText({
    cost: usage.earlier + usage.task,
    contextTokens: usage.contextTokens,
    contextWindow: usage.contextWindow || (settings && settings.contextWindow) || 0,
    maxCost: settings && settings.maxCost,
  });
}

// The one-line description of a shared event: who the session's owner (or an admin) now shares it with.
function sharedEventText(event) {
  const users = (event.data && Array.isArray(event.data.users)) ? event.data.users : [];
  return `${event.user || 'someone'} ` + (users.length ? `shared the session with ${users.join(', ')}`
    : 'stopped sharing the session');
}

function transcriptItems(events) {
  const items = [];
  const toolCalls = new Map();
  const permissions = new Map();
  let streaming = null; // the message that the next chunk of the same kind is appended to
  let plan = null;      // the plan card of the current turn

  for (const event of events) {
    const data = event.data || {};
    switch (event.type) {
      case 'cleared':
        // the conversation started over: what came before is not part of the transcript
        items.length = 0;
        toolCalls.clear();
        permissions.clear();
        streaming = null;
        plan = null;
        items.push({ type: 'divider', time: event.time, text: 'session cleared' + (event.user ? ' by ' + event.user : '') });
        break;
      case 'user_prompt':
      case 'wakeup':
        streaming = null;
        plan = null;
        items.push({ type: 'user', who: event.type === 'wakeup' ? wakeupText(event) : event.user, time: event.time,
          text: data.text });
        break;
      case 'update':
        switch (data.sessionUpdate) {
          case 'agent_message_chunk':
          case 'agent_thought_chunk': {
            const kind = data.sessionUpdate === 'agent_message_chunk' ? 'agent' : 'thought';
            if (!streaming || streaming.kind !== kind) {
              streaming = { type: 'message', kind, time: event.time, text: '' };
              items.push(streaming);
            }
            streaming.text += textOf(data.content);
            break;
          }
          case 'tool_call':
          case 'tool_call_update': {
            let card = toolCalls.get(data.toolCallId);
            if (!card) {
              card = { type: 'tool', time: event.time, title: '', status: '', output: null };
              toolCalls.set(data.toolCallId, card);
              items.push(card);
              streaming = null;
            }
            if (data.title) card.title = data.title;
            if (data.status) card.status = data.status;
            const output = toolOutput(data);
            if (output !== null) card.output = output;
            break;
          }
          case 'plan':
            if (!plan) {
              plan = { type: 'plan', time: event.time, entries: [] };
              items.push(plan);
              streaming = null;
            }
            plan.entries = data.entries || [];
            break;
          default: break; // updates the page does not show
        }
        break;
      case 'permission_request': {
        streaming = null;
        const card = {
          type: 'permission',
          time: event.time,
          title: (data.toolCall && data.toolCall.title) || data.toolCallId,
          options: data.options || [],
          result: '',
        };
        permissions.set(data.toolCallId, card);
        items.push(card);
        break;
      }
      case 'permission_resolved': {
        const card = permissions.get(data.toolCallId);
        if (!card) break;
        const chosen = card.options.find((option) => option.optionId === data.optionId);
        if (data.timedOut) card.result = 'Nobody answered in time: ' + (chosen ? chosen.name : 'cancelled');
        else if (data.auto) card.result = 'Approved automatically: ' + (chosen ? chosen.name : data.optionId);
        else if (data.outcome === 'selected') card.result = `${event.user || 'someone'} chose: ${chosen ? chosen.name : data.optionId}`;
        else card.result = 'Cancelled';
        break;
      }
      case 'turn_end':
        streaming = null;
        items.push({ type: 'divider', time: event.time, text: turnEndText(data.stopReason) });
        break;
      case 'error':
        streaming = null;
        items.push({ type: 'error', time: event.time, text: data.message || 'Error' });
        break;
      case 'file_uploaded':
      case 'repository_cloned':
      case 'inputs_mounted':
        items.push({ type: 'divider', time: event.time, text: workspaceEventText(event) });
        break;
      case 'secrets_refreshed':
        items.push({ type: 'divider', time: event.time, text: secretsRefreshedText(event) });
        break;
      case 'resumed':
        items.push({ type: 'divider', time: event.time, text: resumedText(event) });
        break;
      case 'compacting':
        streaming = null;
        items.push({ type: 'divider', time: event.time, text: compactingText(event) });
        break;
      case 'compacted':
        items.push({ type: 'divider', time: event.time, text: compactedText(event) });
        break;
      case 'user_profile_refreshed': {
        const count = event.data && event.data.count != null ? event.data.count : '?';
        items.push({ type: 'divider', time: event.time, text: `${event.user || 'someone'} refreshed the user profile (${count} file(s))` });
        break;
      }
      case 'shared':
        items.push({ type: 'divider', time: event.time, text: sharedEventText(event) });
        break;
      default: break;
    }
  }
  return items;
}

// A message's text as HTML: its fenced code blocks (codeSegments, in codeblocks.js) as code with their language,
// the rest as it is. Everything goes through esc().
function textHtml(text) {
  return codeSegments(text || '').map((segment) => (segment.type === 'text' ? esc(segment.text)
    : `<div class="code-block"><div class="code-header">${esc(segment.lang || 'code')}</div>`
      + `<pre><code>${esc(segment.code)}</code></pre></div>`)).join('');
}

function itemHtml(item) {
  const when = formatTimeFull(item.time);
  const tip = when ? ` title="${esc(when)}"` : '';
  switch (item.type) {
    case 'user': {
      const who = [item.who, formatTime(item.time)].filter(Boolean).join(' · ');
      return `<div class="msg user"${tip}><span class="who">${esc(who)}</span>${textHtml(item.text)}</div>`;
    }
    case 'message':
      return `<div class="msg ${item.kind}"${tip}>${textHtml(item.text)}</div>`;
    case 'tool': {
      const status = item.status
        ? `<span class="status status-${cssToken(item.status)}">${esc(item.status.replace('_', ' '))}</span>` : '';
      const output = item.output !== null ? `<pre>${esc(item.output)}</pre>` : '';
      return `<div class="card tool"${tip}><div class="head">${status}<span class="title">${esc(item.title)}</span></div>${output}</div>`;
    }
    case 'plan': {
      const entries = item.entries
        .map((entry) => `<li class="${cssToken(entry.status)}">${esc(entry.content)}</li>`).join('');
      return `<div class="card plan"${tip}><div class="title">Plan</div><ol>${entries}</ol></div>`;
    }
    case 'permission': {
      const options = item.options.map((option) => esc(option.name)).join(' / ');
      return `<div class="card permission"${tip}><div class="title">Permission needed: ${esc(item.title)}</div>`
        + `<div class="options">${esc(options)}</div><div class="result">${esc(item.result)}</div></div>`;
    }
    case 'divider':
      return `<div class="divider"${tip}>${esc(item.text)}</div>`;
    case 'error':
      return `<div class="msg error"${tip}>${esc(item.text)}</div>`;
    default:
      return '';
  }
}

// session: the API's session object; events: everything received for it; context: who exports, when.
function buildTranscriptHtml(session, events, context) {
  const items = transcriptItems(events);
  const meta = [
    session.agent || 'agent',
    'image ' + session.image,
    ...(session.capabilities && session.capabilities.length ? ['capabilities ' + session.capabilities.join(', ')] : []),
    ...(session.repository ? ['repository ' + session.repository.url
      + (session.repository.branch ? ' (' + session.repository.branch + ')' : '')] : []),
    'owner ' + session.owner,
    'session ' + session.id,
  ].join(' · ');
  const exported = `Exported ${formatTime(context.exportedAt)}${context.exportedBy ? ' by ' + context.exportedBy : ''}`
    + ` · ${events.length} events`;
  // The server keeps a limited number of events per session; say so when the start is missing.
  const truncated = events.length && events[0].seq > 1 && events[0].type !== 'cleared'
    ? '<p class="meta">The server no longer holds the first events of this session; the transcript starts later.</p>'
    : '';
  return '<!doctype html>\n<html lang="en"><head><meta charset="utf-8">'
    + '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'">'
    + '<meta name="viewport" content="width=device-width, initial-scale=1">'
    + `<title>${esc(session.title)} · bob-crew transcript</title><style>${TRANSCRIPT_CSS}</style></head><body><main>`
    + `<header><h1>${esc(session.title)}</h1><p class="meta">${esc(meta)}</p>`
    + `<p class="meta">${esc(exported)}</p>${truncated}</header>\n`
    + items.map(itemHtml).join('\n')
    + '\n</main></body></html>\n';
}

function transcriptFileName(session, when) {
  const slug = String(session.title || '').toLowerCase().replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '').slice(0, 60) || 'session';
  const stamp = when.toISOString().slice(0, 16).replace(/[-:]/g, '').replace('T', '-');
  return `${slug}-${stamp}.html.gz`;
}

async function gzipText(text) {
  const stream = new Blob([text], { type: 'text/html' }).stream().pipeThrough(new CompressionStream('gzip'));
  return new Response(stream).blob();
}

async function exportTranscript(session, events, exportedBy) {
  const now = new Date();
  const html = buildTranscriptHtml(session, events, { exportedAt: now, exportedBy });
  const blob = new Blob([await gzipText(html)], { type: 'application/gzip' });
  const link = document.createElement('a');
  link.href = URL.createObjectURL(blob);
  link.download = transcriptFileName(session, now);
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(link.href), 10000);
}
