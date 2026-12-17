// Checks the Bob task export (Bob Shell's /export):  node bobcrew-ui/src/test/js/bob-export.test.js
// Needs Node 18 or newer. Maven runs it in the test phase (exec-maven-plugin in bobcrew-ui/pom.xml); -DskipTests skips it.
const fs = require('fs'), vm = require('vm'), path = require('path'), assert = require('assert');
const ctx = vm.createContext({});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/bob-export.js'), 'utf8'), ctx);

// the shape of Bob's _bob/task/export
const exported = {
  version: 1, exportedAt: 1765972800000, workspace: '/opt/workspace',
  tasks: [{
    task: { id: 'task-1', title: 'Check the cluster', status: 'completed', createdAt: 1765972800000, gitBranch: 'main',
      gitSha: '0123456789abcdef' },
    messages: [
      { role: 'system', data: { content: 'You are Bob' } },
      { role: 'user', data: { content: 'Is it up?' } },
      { role: 'assistant', data: { content: 'Let me look.', toolCalls: [{ name: 'execute_command' }] } },
      { role: 'tool', data: { toolUsage: { signature: { name: 'execute_command', arguments: { cwd: '/x', command: 'curl -sf node1' } },
        parameterRenderHints: { cwd: 'hidden' } } } },
      { role: 'assistant', data: { content: 'It is up.' } },
      { role: 'user', data: { content: 'Thanks' } },
      { role: 'tool', data: { toolUsage: { signature: { name: 'list_files', arguments: { path: { a: 1 } } } } } },
    ],
  }],
};

assert.strictEqual(ctx.bobExportMarkdown(exported), [
  '# Check the cluster',
  '**Status:** completed  **Date:** 2025-12-17  **Branch:** main  **Commit:** 0123456',
  '### 👤 User\n\nIs it up?',
  '### 🤖 Assistant\n\n> 🔧 called: execute_command\n\nLet me look.\n\n> 🔧 **execute_command** — curl -sf node1\n\n'
    + '### 🤖 Assistant\n\nIt is up.',
  '### 👤 User\n\nThanks',
  '> 🔧 **list_files** — {"a":1}',
].join('\n\n---\n\n'));

// JSON as Bob writes it
assert.strictEqual(ctx.bobExportText(exported, 'json'), JSON.stringify(exported, null, 2));

// Bob's file names; several tasks are separated as Bob separates them
const now = new Date('2026-12-17T10:00:00Z');
assert.strictEqual(ctx.bobExportFileName(exported, 'json', now), 'bob-task-task-1-2026-12-17.json');
const two = { ...exported, tasks: [exported.tasks[0], { task: { id: 't/2', status: 'active' }, messages: [] }] };
assert.strictEqual(ctx.bobExportFileName(two, 'markdown', now), 'bob-tasks-task-1-2026-12-17.md');
assert(ctx.bobExportMarkdown(two).endsWith('\n\n===\n\n# t/2\n\n---\n\n**Status:** active'));
assert.strictEqual(ctx.bobExportFileName({ tasks: [{ task: { id: '../x' } }] }, 'json', now), 'bob-task-.._x-2026-12-17.json');

console.log('bob-export: all ok');
