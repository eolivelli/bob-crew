'use strict';

// The agent's own export of a session, as Bob Shell's `/export <json|markdown>` writes it, for bug reports to
// Bob's team. The server answers Bob's `_bob/task/export` ({version, exportedAt, workspace, tasks: [{task,
// messages}]}); JSON is that, as Bob writes it, and Markdown is Bob's own rendering of it, ported here (Bob 2.1.0).

// Bob's file names: bob-task-<task id>-<date>.<ext> for one task, bob-tasks-<id>-<date>.<ext> for several.
function bobExportFileName(exported, format, now) {
  const date = now.toISOString().slice(0, 10);
  const extension = format === 'markdown' ? 'md' : 'json';
  const tasks = (exported && exported.tasks) || [];
  const first = tasks[0] && tasks[0].task && tasks[0].task.id;
  const id = String(first || 'export').replace(/[^A-Za-z0-9._-]/g, '_');
  return `${tasks.length > 1 ? 'bob-tasks' : 'bob-task'}-${id}-${date}.${extension}`;
}

function bobExportText(exported, format) {
  return format === 'markdown' ? bobExportMarkdown(exported) : JSON.stringify(exported, null, 2);
}

// The first argument of a tool call that is not hidden, as Bob shows it; "done" if there is none.
function bobToolArgument(message) {
  const usage = (message.data && message.data.toolUsage) || {};
  const hints = usage.parameterRenderHints || {};
  const args = (usage.signature && usage.signature.arguments) || {};
  const entry = Object.entries(args).find(([name]) => hints[name] !== 'hidden');
  if (!entry) return 'done';
  return typeof entry[1] === 'string' ? entry[1] : JSON.stringify(entry[1]);
}

function bobMessageMarkdown(message) {
  const data = message.data || {};
  if (message.role === 'system') return null;
  if (message.role === 'tool') {
    const name = (data.toolUsage && data.toolUsage.signature && data.toolUsage.signature.name) || 'tool';
    return `> \u{1F527} **${name}** — ${bobToolArgument(message)}`;
  }
  const parts = [];
  if (message.role === 'user') {
    parts.push('### \u{1F464} User', data.content ?? '');
  } else {
    parts.push('### \u{1F916} Assistant');
    if (data.toolCalls && data.toolCalls.length > 0) {
      parts.push(`> \u{1F527} called: ${data.toolCalls.map((call) => call.name).join(', ')}`);
    }
    parts.push(data.content ?? '');
  }
  return parts.join('\n\n');
}

function bobTaskMarkdown(entry) {
  const task = entry.task || {};
  const header = [`# ${task.title || task.id}`];
  const meta = [`**Status:** ${task.status}`];
  if (task.createdAt) meta.push(`**Date:** ${new Date(task.createdAt).toISOString().slice(0, 10)}`);
  if (task.gitBranch) meta.push(`**Branch:** ${task.gitBranch}`);
  if (task.gitSha) meta.push(`**Commit:** ${task.gitSha.slice(0, 7)}`);
  header.push(meta.join('  '));
  const sections = [...header];
  let turn = [];
  for (const text of (entry.messages || []).map(bobMessageMarkdown).filter((text) => text !== null)) {
    // each user message starts a section; what follows it, up to the next one, is one more
    if (text.startsWith('### \u{1F464} User')) {
      if (turn.length > 0) {
        sections.push(turn.join('\n\n'));
        turn = [];
      }
      sections.push(text);
    } else {
      turn.push(text);
    }
  }
  if (turn.length > 0) sections.push(turn.join('\n\n'));
  return sections.join('\n\n---\n\n');
}

function bobExportMarkdown(exported) {
  return ((exported && exported.tasks) || []).map(bobTaskMarkdown).join('\n\n===\n\n');
}

// Has the browser save `text` as a file.
function downloadText(text, fileName, type) {
  const link = document.createElement('a');
  link.href = URL.createObjectURL(new Blob([text], { type }));
  link.download = fileName;
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(link.href), 10000);
}
