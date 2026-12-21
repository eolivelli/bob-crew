'use strict';

// Everything the agent or another user wrote is put on the page with textContent only,
// never as HTML.

const $ = (id) => document.getElementById(id);

const BELL_KEY = 'bobcrew.bell';

function readBellPreference() {
  try { return localStorage.getItem(BELL_KEY) === '1'; } catch (e) { return false; }
}

const state = {
  user: '',             // who this UI is signed in as
  loginNeeded: false,   // the UI logs its user in with an identity provider, and nobody is logged in
  ci: false,            // CI mode: the page shows the one session of a CI job
  servers: [],          // list of configured servers [{name, url}]
  roles: [],            // available roles [{id, name, description, image, secrets, repository, branch, capabilities, memory, cpus}]
  serverLimits: new Map(), // server name -> {capabilities, maxMemoryBytes, maxCpus} from its /me
  metricsTimer: null,   // refreshes the metrics panel while it is open
  uploading: false,     // an upload is in progress
  sessions: [],
  current: null,        // id of the selected session
  archives: [],         // archived sessions the user may read, with the server each is on
  archive: null,        // the archived session shown instead of a live one, or null
  source: null,         // its EventSource
  events: [],           // every event received for it, for the transcript export
  toolCalls: new Map(), // toolCallId -> card elements
  permissions: new Map(),
  streaming: null,      // {kind, body}: the message that chunks are appended to
  liveUsage: null,      // the agent's latest usage report (nextLiveUsage), or null
  plan: null,           // the plan card of the current turn
  bellEnabled: readBellPreference(), // ring when the agent needs the user
  bellBaseline: null,   // the selected session's last event number before the page listened to it
  selection: 0,         // counts selections, so that a late answer for an earlier one is dropped
  status: null,         // the selected session's status
  inTurn: false,        // a prompt turn is open (between user_prompt and turn_end)
  workAfterTurn: false, // the agent went on working after its turn ended, so STOP stays usable
  eventTime: null,      // when the event being rendered happened; the boxes it adds carry it as their tooltip
  wakeups: [],          // the selected session's pending wake-ups, as GET /sessions/{id}/wakeups answers
};

/** Update kinds that mean the agent is doing something, as opposed to reporting its mode or commands. */
const WORK_UPDATES = new Set(['agent_message_chunk', 'agent_thought_chunk', 'tool_call', 'tool_call_update', 'plan']);

function currentSession() {
  if (!state.current) return null;
  return state.sessions.find((s) => s.id === state.current || (s.server && `${s.server}:${s.id}` === state.current)) || null;
}

function sessionApi(subPath) {
  const session = currentSession();
  if (session && session.server) {
    return `/servers/${encodeURIComponent(session.server)}/sessions/${encodeURIComponent(session.id)}${subPath || ''}`;
  }
  return `/sessions/${encodeURIComponent(state.current)}${subPath || ''}`;
}

// Returns the response; throws with the server's message when it is not a success.
async function call(method, path, body) {
  return checked(await fetch('/api' + path, {
    method,
    headers: { 'X-BobCrew': '1', ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  }));
}

async function checked(response) {
  if (!response.ok) {
    let message = response.status + ' ' + response.statusText;
    let login = null;
    try {
      const detail = await response.json();
      if (detail && (detail.error || detail.message)) message = detail.error || detail.message;
      if (response.status === 401 && detail && detail.login) login = detail.login;
    } catch (e) { /* not JSON */ }
    // CI mode: the job's login page
    if (login === '/ci-login.html') location.assign(login);
    else if (login) showLogin(message);
    throw new Error(message);
  }
  return response;
}

// The UI logs its user in with an identity provider, and nobody is (or no longer) logged in: offer the login
// instead of the sessions. /login is this UI's own page, which sends the browser on to the provider.
function showLogin(message) {
  state.loginNeeded = true;
  document.body.classList.add('logged-out');
  $('login-message').textContent = message;
  $('login-view').hidden = false;
  $('logout').hidden = true;
}

async function api(method, path, body) {
  const response = await call(method, path, body);
  return response.status === 204 || response.status === 202 ? null : response.json();
}

function notify(message) {
  if (state.loginNeeded) return; // the login view says what is wrong
  const notice = $('notice');
  notice.textContent = message + '  (click to dismiss)';
  notice.hidden = false;
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

// ---- session list -------------------------------------------------------

async function refreshServers() {
  try {
    state.servers = await api('GET', '/servers');
  } catch (e) {
    state.servers = [];
  }
  const select = $('new-server');
  const prev = select.value;
  select.replaceChildren(...state.servers.map((s) => {
    const option = el('option', '', s.name);
    option.value = s.name;
    return option;
  }));
  if (prev && state.servers.some((s) => s.name === prev)) {
    select.value = prev;
  } else if (state.servers.length) {
    select.value = state.servers[0].name;
  }
  select.hidden = state.servers.length <= 1;
}

async function refreshRoles() {
  try {
    state.roles = (await api('GET', '/roles')) || [];
  } catch (e) {
    state.roles = [];
  }
  const dropdown = $('new-role');
  const prev = dropdown.value;
  const none = el('option', '', 'No role');
  none.value = '';
  dropdown.replaceChildren(none, ...state.roles.map((role) => {
    const option = el('option', '', role.name);
    option.value = role.id;
    option.title = [role.description, role.image ? 'image ' + role.image : '',
      role.secrets && role.secrets.length ? 'secrets ' + role.secrets.join(', ') : '',
      role.repository ? 'clones ' + role.repository + (role.branch ? ' (' + role.branch + ')' : '') : '',
      role.capabilities && role.capabilities.length ? 'capabilities ' + role.capabilities.join(', ') : '',
      role.memory ? 'memory ' + role.memory : '', role.cpus ? role.cpus + ' CPUs' : '']
      .filter(Boolean).join(' · ');
    return option;
  }));
  if (state.roles.some((role) => role.id === prev)) dropdown.value = prev;
  $('new-role-row').hidden = !state.roles.length;
  // only when the selection changed, so that what the user typed under Options survives a refresh
  updateOptions(dropdown.value !== prev);
}

const CAPABILITIES = ['docker', 'libvirt'];

// Asks the selected server what sessions may ask for (once per server).
async function refreshServerLimits() {
  const server = $('new-server').value;
  if (!state.serverLimits.has(server)) {
    try {
      const me = await api('GET', server ? `/servers/${encodeURIComponent(server)}/me` : '/me');
      state.serverLimits.set(server, {
        capabilities: (me && me.capabilities) || [],
        maxMemoryBytes: me ? me.maxMemoryBytes : null,
        maxCpus: me ? me.maxCpus : null,
      });
    } catch (e) {
      state.serverLimits.set(server, { capabilities: [], maxMemoryBytes: null, maxCpus: null });
    }
  }
  updateOptions(false);
}

// A capability box shows when the server allows it or the role asks for it. With roleChanged, everything
// under Options takes the role's values, which are defaults: the user may change any of them, and untick
// the role's capabilities.
function updateOptions(roleChanged) {
  const limits = state.serverLimits.get($('new-server').value) || { capabilities: [] };
  const role = state.roles.find((r) => r.id === $('new-role').value);
  const fromRole = (role && role.capabilities) || [];
  $('role-info').disabled = !role;
  for (const name of CAPABILITIES) {
    $(`cap-${name}-label`).hidden = !limits.capabilities.includes(name) && !fromRole.includes(name);
    if (roleChanged) $(`cap-${name}`).checked = fromRole.includes(name);
  }
  if (roleChanged) {
    $('new-repository').value = (role && role.repository) || '';
    $('new-branch').value = (role && role.branch) || '';
    $('new-memory').value = (role && role.memory) || '';
    $('new-cpus').value = (role && role.cpus) || '';
    if (fromRole.length || (role && role.repository)) $('new-options').open = true;
  }
  const caps = [limits.maxMemoryBytes ? `memory up to ${formatBytes(limits.maxMemoryBytes)}` : '',
    limits.maxCpus ? `up to ${limits.maxCpus} CPUs` : ''].filter(Boolean);
  $('new-limits').textContent = caps.length ? `This server allows ${caps.join(' and ')}.` : '';
}

$('new-server').addEventListener('change', () => refreshServerLimits());
$('new-role').addEventListener('change', () => updateOptions(true));

async function refreshSessions() {
  try {
    if (state.servers.length > 1) {
      const lists = await Promise.all(state.servers.map(async (srv) => {
        try {
          const res = await api('GET', `/servers/${encodeURIComponent(srv.name)}/sessions`);
          return (res || []).map((s) => ({ ...s, server: srv.name }));
        } catch (e) {
          return [];
        }
      }));
      state.sessions = lists.flat();
    } else {
      const single = await api('GET', '/sessions');
      const defaultName = state.servers.length === 1 ? state.servers[0].name : '';
      state.sessions = (single || []).map((s) => ({ ...s, server: s.server || defaultName }));
    }
  } catch (e) {
    notify(e.message);
    return;
  }
  const list = $('sessions');
  list.replaceChildren();

  const serverNames = [...new Set(state.sessions.map((s) => s.server || 'default'))];
  const hasMultiple = state.servers.length > 1 || serverNames.length > 1;

  for (const sName of serverNames) {
    if (hasMultiple) {
      list.append(el('li', 'server-group-header', sName));
    }
    const serverSessions = state.sessions.filter((s) => (s.server || 'default') === sName);
    for (const session of serverSessions) {
      const isSelected = session.id === state.current || (session.server && `${session.server}:${session.id}` === state.current);
      const item = el('li', isSelected ? 'selected' : '');
      item.append(el('span', 'name', session.title),
        el('span', 'sub', `${session.status.toLowerCase()} · ${session.owner} · ${session.image}`
          + (session.capabilities && session.capabilities.length ? ` · ${session.capabilities.join(', ')}` : '')));
      item.addEventListener('click', () => select(session.id, session.server));
      list.append(item);
    }
  }
  const current = currentSession();
  if (current) showHeader(current);
  // CI mode: the job's one session opens by itself, once the job has started it
  if (state.ci && !state.current && state.sessions.length === 1) select(state.sessions[0].id, state.sessions[0].server);
}

function showHeader(session) {
  $('session-header').hidden = false;
  $('session-title').textContent = session.title;
  const serverInfo = session.server ? ` · server ${session.server}` : '';
  $('session-meta').textContent =
    `${session.agent || 'agent'}${serverInfo} · image ${session.image}`
    + (session.capabilities && session.capabilities.length ? ` · capabilities ${session.capabilities.join(', ')}` : '')
    + (session.resources ? ` · ${resourcesText(session.resources)}` : '')
    + (session.secrets && session.secrets.length ? ` · secrets ${session.secrets.join(', ')}` : '')
    + (session.ownApiKey ? ' · own API key' : '')
    + (session.repository ? ` · repository ${session.repository.url}`
      + (session.repository.branch ? ` (${session.repository.branch})` : '') : '')
    + `${session.containerId ? ' · container ' + session.containerId : ''} · owner ${session.owner}`
    + (session.sharedWith && session.sharedWith.length ? ` · shared with ${session.sharedWith.join(', ')}` : '');
  setStatus(session.status);
  const select = $('session-mode');
  select.replaceChildren(...(session.modes || []).map((mode) => {
    const option = el('option', '', mode.name);
    option.value = mode.id;
    return option;
  }));
  select.hidden = !(session.modes || []).length;
  if (session.currentMode) select.value = session.currentMode;
}

// Agents such as Bob can end a turn while work they started goes on; the server passes STOP on to them then too.
function updateCancel() {
  $('cancel').disabled = !(state.status === 'RUNNING' || (state.status === 'IDLE' && state.workAfterTurn));
}

function setStatus(status) {
  const badge = $('session-status');
  badge.textContent = status.toLowerCase();
  badge.className = 'badge ' + status.toLowerCase();
  const open = status === 'IDLE' || status === 'RUNNING';
  $('prompt-form').hidden = !open;
  $('prompt-form').querySelector('button').disabled = status !== 'IDLE';
  state.status = status;
  updateCancel();
  $('clear').disabled = status !== 'IDLE';
  $('compact').disabled = status !== 'IDLE';
  $('usage').disabled = !open;
  $('restart').hidden = status !== 'FAILED';
  $('metrics-toggle').disabled = status === 'CLOSED';
  $('upload').disabled = !open || state.uploading;
  $('session-mode').disabled = !open;
  const session = currentSession();
  $('refresh-secrets').disabled = !open || !(session && session.secrets && session.secrets.length);
  $('refresh-user-profile').disabled = !open;
}

// ---- one session --------------------------------------------------------

// Empties the transcript and forgets the session shown, live or archived.
function resetView() {
  hideRoles();
  hideMetrics();
  if (state.source) state.source.close();
  state.source = null;
  state.events = [];
  state.toolCalls.clear();
  state.permissions.clear();
  state.streaming = null;
  state.plan = null;
  state.inTurn = false;
  state.workAfterTurn = false;
  $('transcript').replaceChildren();
  $('usage-text').hidden = true; // another session's figures
  state.liveUsage = null;
  showWakeups([]);
}

// ---- wake-ups -------------------------------------------------------------

// The pending wake-ups of the selected session, each with a button that cancels it.
function showWakeups(wakeups) {
  state.wakeups = wakeups;
  const list = $('wakeup-list');
  list.replaceChildren(...wakeups.map((wakeup) => {
    const item = el('li');
    item.append(el('span', 'text', wakeupSummary(wakeup)));
    const cancel = el('button', '', 'Cancel');
    cancel.type = 'button';
    cancel.title = 'Cancel this wake-up: the agent will not be woken for it';
    cancel.addEventListener('click', async () => {
      cancel.disabled = true;
      try {
        await api('DELETE', sessionApi('/wakeups/' + encodeURIComponent(wakeup.id)));
      } catch (e) {
        cancel.disabled = false;
        notify('Could not cancel the wake-up: ' + e.message);
      }
    });
    item.append(cancel);
    return item;
  }));
  $('wakeups').hidden = wakeups.length === 0;
}

async function loadWakeups() {
  const selection = state.selection;
  try {
    const wakeups = await api('GET', sessionApi('/wakeups'));
    if (state.selection === selection && Array.isArray(wakeups)) showWakeups(wakeups);
  } catch (e) { /* an older server: no wake-ups */ }
}

function select(id, serverName) {
  resetView();
  leaveArchive();
  state.current = id;
  const session = state.sessions.find((s) => s.id === id && (!serverName || s.server === serverName))
      || state.sessions.find((s) => s.id === id);
  const server = serverName || (session ? session.server : null);
  const hashKey = server ? `${server}:${id}` : id;
  history.replaceState(null, '', '#' + hashKey);
  if (session) showHeader(session);
  refreshSessions();

  openEvents(id, server);
}

// Opens the event stream of the selected session. The stream starts at the beginning, so what the session already
// holds is replayed; the bell must stay silent for it, hence the baseline: the session's last sequence number
// before listening (null when it cannot be read, which keeps the bell silent for this stream).
async function openEvents(id, server) {
  const selection = ++state.selection;
  state.source = null;
  state.bellBaseline = null;
  try {
    const info = await api('GET', sessionApi());
    if (info && Number.isFinite(info.lastSeq)) state.bellBaseline = info.lastSeq;
  } catch (e) { /* no bell for this stream */ }
  if (state.selection !== selection) return; // another session was selected meanwhile
  loadWakeups();

  // On a reconnect the browser sends Last-Event-ID, so the server resumes where we were.
  const eventPath = server ? `/api/servers/${encodeURIComponent(server)}/sessions/${encodeURIComponent(id)}/events?after=0`
      : `/api/sessions/${encodeURIComponent(id)}/events?after=0`;
  const source = new EventSource(eventPath);
  state.source = source;
  source.onmessage = (message) => {
    if (state.source !== source) return;
    const event = JSON.parse(message.data);
    state.events.push(event);
    render(event);
    if (shouldRing(event, state.bellEnabled, state.bellBaseline)) playBell();
  };
  source.addEventListener('end', () => {
    source.close();
    state.eventTime = null;
    add(el('div', 'divider', 'session ended'));
  });
}

function add(node) {
  if (state.eventTime) {
    node.dataset.time = state.eventTime;
    node.title = timeTitle(state.eventTime, Date.now());
  }
  $('transcript').append(node);
  node.scrollIntoView({ block: 'end' });
}

// A message whose fenced code blocks are shown as code, each with its copy button, and the rest with its links.
function formatted(className, text) {
  const node = el('div', className);
  setFormatted(node, text);
  return node;
}

function setFormatted(node, text) {
  node.rawText = text;
  node.replaceChildren(...messageNodes(text, linkify,
      () => notify('The browser did not allow copying to the clipboard')));
}

function linked(tag, className, text) {
  const node = el(tag, className);
  node.append(...linkify(text));
  return node;
}

// A box of the transcript with a button beside it that copies its text to the clipboard. The text is asked for
// when the button is clicked, since boxes go on changing (a message streams in, a tool call gets its output).
// `side` is 'user' for boxes on the right, whose button goes on their left.
function withCopy(box, text, side) {
  const row = el('div', 'box' + (side ? ' ' + side : ''));
  const button = el('button', 'copy', 'Copy');
  button.type = 'button';
  button.title = 'Copy this text to the clipboard';
  button.addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(text());
      button.textContent = 'Copied';
      setTimeout(() => { button.textContent = 'Copy'; }, 1500);
    } catch (e) {
      notify('The browser did not allow copying to the clipboard');
    }
  });
  row.append(box, button);
  return row;
}

// A message with its copy button; returns the message, which is what streaming goes on filling.
function addMessage(message) {
  // the text as written: its code blocks' labels and buttons are not part of it
  add(withCopy(message, () => message.rawText ?? message.textContent, message.classList.contains('user') ? 'user' : ''));
  return message;
}

// What a card says, part by part: its title, then each block of text in it.
function cardText(card) {
  return joinParts([...card.querySelectorAll('.title, pre:not([hidden]), li')].map((part) => part.textContent));
}

// ---- rendering events into the transcript ------------------------------

function render(event) {
  const data = event.data || {};
  state.eventTime = event.time || null;
  const usage = nextLiveUsage(state.liveUsage, event);
  if (usage !== state.liveUsage) showLiveUsage(usage);
  switch (event.type) {
    case 'user_prompt':
    case 'wakeup':
      state.streaming = null;
      state.plan = null;
      state.inTurn = true;
      state.workAfterTurn = false;
      updateCancel();
      if (event.type === 'wakeup') add(el('div', 'divider', wakeupText(event)));
      addMessage(formatted(event.type === 'wakeup' ? 'msg user wakeup' : 'msg user', data.text || ''));
      break;
    case 'wakeups':
      showWakeups(data.wakeups || []);
      if (event.user) add(el('div', 'divider', `${event.user} changed the wake-ups`));
      break;
    case 'update':
      if (!state.inTurn && !state.workAfterTurn && WORK_UPDATES.has(data.sessionUpdate)) {
        state.workAfterTurn = true;
        updateCancel();
        add(el('div', 'divider', 'the agent is still working after its turn ended'));
      }
      renderUpdate(data);
      break;
    case 'cleared':
      // everything before it is gone from the server's log too
      state.events = [event];
      state.toolCalls.clear();
      state.permissions.clear();
      state.streaming = null;
      state.plan = null;
      state.inTurn = false;
      state.workAfterTurn = false;
      updateCancel();
      $('transcript').replaceChildren();
      add(el('div', 'divider', 'session cleared' + (event.user ? ' by ' + event.user : '')));
      break;
    case 'permission_request': renderPermission(data); break;
    case 'permission_resolved': resolvePermission(event); break;
    case 'turn_end':
      state.streaming = null;
      state.inTurn = false;
      add(el('div', 'divider', turnEndText(data.stopReason)));
      break;
    case 'status':
      setStatus(data.status);
      break;
    case 'error':
      // the server has given up on the turn, if there was one; the agent may not have, and what it sends from
      // here on must make Stop usable again
      state.streaming = null;
      state.inTurn = false;
      updateCancel();
      addMessage(linked('div', 'msg error', data.message || 'Error'));
      break;
    case 'file_uploaded':
    case 'repository_cloned':
    case 'inputs_mounted':
      add(el('div', 'divider', workspaceEventText(event)));
      break;
    case 'secrets_refreshed':
      add(el('div', 'divider', secretsRefreshedText(event)));
      break;
    case 'resumed':
      // the agent's earlier turns are over, whatever they were doing
      state.streaming = null;
      state.inTurn = false;
      state.workAfterTurn = false;
      add(el('div', 'divider', resumedText(event)));
      break;
    case 'compacting':
      // the agent's summary is a turn, without a prompt of the user's
      state.streaming = null;
      state.plan = null;
      state.inTurn = true;
      state.workAfterTurn = false;
      updateCancel();
      add(el('div', 'divider', compactingText(event)));
      break;
    case 'compacted':
      add(el('div', 'divider', compactedText(event)));
      break;
    case 'user_profile_refreshed': {
      const count = event.data && event.data.count != null ? event.data.count : '?';
      add(el('div', 'divider', `${event.user || 'someone'} refreshed the user profile (${count} file(s))`));
      break;
    }
    case 'shared':
      add(el('div', 'divider', sharedEventText(event)));
      refreshSessions();
      break;
    default: break;
  }
}

function renderUpdate(data) {
  switch (data.sessionUpdate) {
    case 'agent_thought_chunk':
      renderChunk('thought', (data.content && data.content.text) || '');
      break;
    case 'agent_message_chunk':
      renderChunk('agent', (data.content && data.content.text) || '');
      break;
    case 'tool_call':
      renderToolCall(data);
      break;
    case 'tool_call_update':
      updateToolCall(data);
      break;
    case 'plan':
      renderPlan(data.entries || []);
      break;
    case 'current_mode_update':
      if (data.currentModeId) $('session-mode').value = data.currentModeId;
      break;
    case 'available_commands_update':
      // the agent lists its slash commands at session start; the page has no use for them
      break;
    case 'session_info_update':
      // the agent's own title and timestamp for the session (the title is a cut-off reply); not shown
      break;
    case 'usage_update':
      // the Cost line shows it (render)
      break;
    default:
      // unknown kinds: pass through visibly rather than dropping them
      {
        const unknown = el('pre', 'card unknown', JSON.stringify(data, null, 2));
        add(withCopy(unknown, () => unknown.textContent));
      }
      break;
  }
}

function renderChunk(kind, text) {
  let streaming = state.streaming;
  if (!streaming || streaming.kind !== kind) {
    const message = addMessage(el('div', 'msg ' + kind));
    streaming = { kind, body: message, text: '' };
    state.streaming = streaming;
  }
  streaming.text += text;
  setFormatted(streaming.body, streaming.text);
  streaming.body.scrollIntoView({ block: 'end' });
}

function renderToolCall(call) {
  state.streaming = null;
  const card = el('div', 'card tool');
  const head = el('div', 'head');
  head.append(el('span', 'title', call.title || call.kind || 'Tool call'));
  if (call.status) head.append(el('span', 'status status-' + call.status, call.status));
  card.append(head);
  if (call.locations && call.locations.length) {
    card.append(el('pre', 'locations', call.locations.map((l) => l.path || JSON.stringify(l)).join('\n')));
  }
  if (call.rawInput) {
    card.append(el('pre', 'input', typeof call.rawInput === 'string' ? call.rawInput : JSON.stringify(call.rawInput, null, 2)));
  }
  const output = el('pre', 'output');
  output.hidden = true;
  card.append(output);
  add(withCopy(card, () => cardText(card)));
  state.toolCalls.set(call.toolCallId, { card, head, output });
}

function updateToolCall(call) {
  const card = state.toolCalls.get(call.toolCallId);
  if (!card) return;
  if (call.status) {
    const existing = card.head.querySelector('.status');
    if (existing) existing.remove();
    card.head.append(el('span', 'status status-' + call.status, call.status));
  }
  if (call.output !== undefined && call.output !== null) {
    const output = typeof call.output === 'string' ? call.output : JSON.stringify(call.output, null, 2);
    card.output.replaceChildren(...linkify(output));
    card.output.hidden = false;
  }
}

function renderPlan(entries) {
  state.streaming = null;
  let card = state.plan;
  if (!card) {
    card = el('div', 'card plan');
    card.append(el('div', 'title', 'Plan'), el('ol'));
    add(withCopy(card, () => cardText(card)));
    state.plan = card;
  }
  const list = card.querySelector('ol');
  list.replaceChildren();
  for (const entry of entries) {
    const item = el('li', entry.status || '', entry.content || '');
    list.append(item);
  }
}

function renderPermission(request) {
  state.streaming = null;
  const card = el('div', 'card permission');
  card.append(el('div', 'title', request.title || 'Permission request'));
  if (request.locations && request.locations.length) {
    card.append(el('pre', 'locations', request.locations.map((l) => l.path || JSON.stringify(l)).join('\n')));
  }
  if (request.rawInput) {
    card.append(el('pre', 'input', typeof request.rawInput === 'string' ? request.rawInput : JSON.stringify(request.rawInput, null, 2)));
  }
  const options = el('div', 'options');
  for (const opt of request.options || []) {
    const option = el('button', opt.kind === 'reject' ? 'danger' : '', opt.name);
    option.type = 'button';
    option.addEventListener('click', async () => {
      try {
        await api('POST', sessionApi('/permissions'), { toolCallId: request.toolCallId, optionId: opt.optionId });
      } catch (e) {
        notify(e.message);
      }
    });
    options.append(option);
  }
  card.append(options);
  add(card);
  state.permissions.set(request.toolCallId, card);
}

function resolvePermission(event) {
  const data = event.data || {};
  const card = state.permissions.get(data.toolCallId);
  if (!card) return;
  const options = card.querySelector('.options');
  if (options) options.remove();
  const who = event.user ? ' by ' + event.user : '';
  card.append(el('div', 'result', data.auto ? `Approved automatically (${data.optionId})`
    : data.optionId ? `Answered (${data.optionId})${who}` : `Cancelled${who}`));
}

// Boxes show when they happened as a tooltip; the age in it is worked out when the pointer arrives, so it is current.
$('transcript').addEventListener('mouseover', (over) => {
  const box = over.target instanceof Element ? over.target.closest('[data-time]') : null;
  if (box) box.title = timeTitle(box.dataset.time, Date.now());
});

// ---- actions ------------------------------------------------------------

$('notice').addEventListener('click', () => { $('notice').hidden = true; });

$('new-session').addEventListener('submit', async (submit) => {
  submit.preventDefault();
  const button = submit.target.querySelector('button');
  button.disabled = true;
  const server = $('new-server').value;
  try {
    const roleId = $('new-role').value;
    // fetched first, so that a vanished role stops us before a session is created
    const role = roleId ? await api('GET', `/roles/${encodeURIComponent(roleId)}`) : null;
    // the fields under Options hold the role's repository and branch unless the user changed them
    const url = $('new-repository').value.trim();
    const branch = $('new-branch').value.trim();
    if (branch && !url) throw new Error('A branch needs a repository: fill in the repository, or clear the branch.');
    // the server clones the repository before it answers, which can take a while
    button.textContent = url ? 'Cloning the repository…' : 'Starting…';
    const createPath = server ? `/servers/${encodeURIComponent(server)}/sessions` : '/sessions';
    // the UI app turns the role into the image and secrets; their values never come here
    const capabilities = CAPABILITIES.filter((name) => $(`cap-${name}`).checked && !$(`cap-${name}-label`).hidden);
    const memory = $('new-memory').value.replace(/\s+/g, '').toUpperCase();
    const cpus = $('new-cpus').value ? Number($('new-cpus').value) : null;
    const resources = { ...(memory ? { memory } : {}), ...(cpus ? { cpus } : {}) };
    const maxCost = $('new-max-cost').value ? Number($('new-max-cost').value) : null;
    const contextWindow = $('new-context-window').value ? Number($('new-context-window').value) : null;
    const response = await call('POST', createPath, {
      title: $('new-title').value.trim() || (role ? role.name : ''),
      ...(role ? { role: role.id } : {}),
      // with a role, always sent, even empty or null: they replace the role's own
      ...(url ? { repository: { url, ...(branch ? { branch } : {}) } } : role ? { repository: null } : {}),
      ...(capabilities.length || role ? { capabilities } : {}),
      ...(Object.keys(resources).length ? { resources } : {}),
      ...(maxCost ? { maxCost } : {}),
      ...(contextWindow ? { contextWindow } : {}),
    });
    const session = await response.json();
    if (server) session.server = server;
    const missing = response.headers.get('X-BobCrew-Missing-Secrets');
    if (missing) {
      notify(`These secrets of the role are not in ~/.bobcrew/secrets.json, so the session has none: ${missing}`);
    }
    $('new-title').value = '';
    state.sessions.unshift(session);
    if (role) {
      // the role's prompt is the session's first prompt; a failure leaves the session usable
      try {
        await api('POST', `${createPath}/${encodeURIComponent(session.id)}/prompt`, { text: role.prompt });
      } catch (e) {
        notify(`The session was created, but the role prompt was not sent: ${e.message}`);
      }
    }
    select(session.id, server);
  } catch (e) {
    notify(e.message);
  } finally {
    button.disabled = false;
    button.textContent = 'New session';
  }
});

async function sendPrompt() {
  const text = $('prompt').value;
  if (!text.trim() || !state.current) return;
  try {
    await api('POST', sessionApi('/prompt'), { text });
    $('prompt').value = '';
  } catch (e) {
    notify(e.message);
  }
}

$('prompt-form').addEventListener('submit', (submit) => { submit.preventDefault(); sendPrompt(); });

$('prompt').addEventListener('keydown', (key) => {
  if (key.key === 'Enter' && !key.shiftKey && !key.isComposing) {
    key.preventDefault();
    sendPrompt();
  } else if (key.key === 'ArrowUp' && !key.shiftKey && !key.ctrlKey && !key.altKey && !key.metaKey && !key.isComposing
      && $('prompt').value === '') {
    // an empty box: bring back this user's last prompt, to send again or to change
    const last = lastPromptOf(state.events, state.user);
    if (last !== null) {
      key.preventDefault();
      $('prompt').value = last;
    }
  }
});

$('cancel').addEventListener('click', async () => {
  try { await api('POST', sessionApi('/cancel')); } catch (e) { notify(e.message); }
});

$('session-mode').addEventListener('change', async (change) => {
  try {
    await api('POST', sessionApi('/mode'), { modeId: change.target.value });
  } catch (e) {
    notify(e.message);
    refreshSessions();
  }
});

// The theme: the choice is remembered in this browser; theme.js already applied it when the page loaded.
$('theme-select').value = readThemeChoice();
$('theme-select').addEventListener('change', (change) => {
  saveThemeChoice(change.target.value);
  applyTheme(change.target.value);
});

// The attention bell: off until the user switches it on, and then remembered in this browser.
$('bell-toggle').checked = state.bellEnabled;
$('bell-toggle').addEventListener('change', (change) => {
  state.bellEnabled = change.target.checked;
  try {
    if (state.bellEnabled) localStorage.setItem(BELL_KEY, '1');
    else localStorage.removeItem(BELL_KEY);
  } catch (e) { /* storage not allowed: the choice lasts until the page is closed */ }
  if (state.bellEnabled) {
    // the click is the user gesture that lets the browser play sounds; ring once so the user knows what to expect
    const ready = prepareBell();
    if (ready) ready.then(playBell, () => notify('The browser did not allow the bell to sound'));
    else notify('This browser cannot play the bell');
  }
});

$('export').addEventListener('click', async () => {
  const session = state.archive || currentSession();
  if (!session) return;
  if (!state.events.length) {
    notify('Nothing to export yet.');
    return;
  }
  try {
    await exportTranscript(session, state.events, state.user);
  } catch (e) {
    notify('Cannot export the transcript: ' + e.message);
  }
});

// Bob Shell's /export of the session (or of the archived one), from the agent's own record: JSON as Bob writes it,
// or Bob's Markdown rendering of it.
$('export-bob').addEventListener('click', async () => {
  const archived = state.archive;
  if (!archived && !currentSession()) return;
  const format = $('export-bob-format').value;
  const button = $('export-bob');
  button.disabled = true;
  try {
    const exported = await api('GET', archived ? archiveApi(archived, '/agent-export') : sessionApi('/agent-export'));
    downloadText(bobExportText(exported, format), bobExportFileName(exported, format, new Date()),
        format === 'markdown' ? 'text/markdown' : 'application/json');
  } catch (e) {
    notify('Cannot export the Bob task: ' + e.message);
  } finally {
    button.disabled = false;
  }
});

$('clear').addEventListener('click', () => {
  if (!currentSession()) return;
  const dialog = $('clear-dialog');
  dialog.returnValue = 'cancel';
  dialog.showModal();
});

$('clear-dialog').addEventListener('close', async () => {
  const choice = $('clear-dialog').returnValue;
  if (choice !== 'keep' && choice !== 'wipe') return;
  try {
    await api('POST', sessionApi('/clear'), { wipeWorkspace: choice === 'wipe' });
    refreshSessions(); // the agent's modes start over
  } catch (e) {
    notify(e.message);
  }
});

// Bob's live usage reports (Bob Shell 2.2.0 and later) keep the Cost line current; the button still asks for the
// whole session's (every task, from Bob's own records).
function showLiveUsage(usage) {
  state.liveUsage = usage;
  const shown = $('usage-text');
  if (!usage) {
    shown.hidden = true;
    return;
  }
  const session = currentSession();
  shown.textContent = liveUsageText(usage, session && session.agentSettings);
  shown.title = 'Live, as the agent reports it after each request to the model: the cost since the session started '
    + '(or was last cleared) and the current task\'s context. Cost asks the agent for every task\'s.';
  shown.hidden = false;
}

$('usage').addEventListener('click', async () => {
  if (!currentSession()) return;
  const shown = $('usage-text');
  $('usage').disabled = true;
  try {
    const usage = await api('GET', sessionApi('/usage'));
    shown.textContent = usageText(usage);
    shown.title = `As of ${new Date().toLocaleTimeString()}; the context is the current task's, as of its last `
      + 'request to the model, out of the window this server assumes. Bob compacts on its own at 90%.';
    shown.hidden = false;
  } catch (e) {
    notify('Cannot get the cost: ' + e.message);
  } finally {
    $('usage').disabled = !(state.status === 'IDLE' || state.status === 'RUNNING');
  }
});

$('compact').addEventListener('click', () => {
  if (!currentSession()) return;
  const dialog = $('compact-dialog');
  $('compact-instructions').value = '';
  dialog.returnValue = 'cancel';
  dialog.showModal();
});

$('compact-dialog').addEventListener('close', async () => {
  if ($('compact-dialog').returnValue !== 'compact') return;
  const instructions = $('compact-instructions').value.trim();
  try {
    await api('POST', sessionApi('/compact'), instructions ? { instructions } : {});
  } catch (e) {
    notify(e.message);
  }
});

// ---- file uploads ---------------------------------------------------------

// The upload going on, while there is one: its abort function, cleared once its body is all sent (the server
// is then writing it into the container, which cancelling here would not stop).
let currentUpload = null;

// Uploads one file at a time; each goes to <folder>/<file name> in the workspace, replacing a file there.
// The progress bar under the header (upload.js) shows how far the current file is, and Cancel upload stops it
// and the files after it.
async function uploadFiles(files, folder) {
  if (!currentSession() || !files.length || state.uploading) return;
  const base = (folder || '').trim().replace(/\/+$/, '');
  const sessionPath = sessionApi('/files');
  state.uploading = true;
  $('upload').disabled = true;
  $('upload-progress').hidden = false;
  const done = [];
  const before = () => (done.length ? ` (uploaded before it: ${done.join(', ')})` : '');
  try {
    for (const [i, file] of files.entries()) {
      $('upload').textContent = `Uploading ${i + 1}/${files.length}…`;
      const path = base ? `${base}/${file.name}` : file.name;
      const started = Date.now();
      const show = (loaded, total, sent) => {
        $('upload-progress-text').textContent = uploadProgressText({
          name: file.name, index: i + 1, count: files.length, loaded, total, elapsedMs: Date.now() - started, sent,
        });
        $('upload-progress-bar').value = total > 0 ? loaded / total : 0;
      };
      show(0, file.size, false);
      $('upload-cancel').disabled = false;
      let result;
      try {
        const request = sendUpload(`/api${sessionPath}?path=${encodeURIComponent(path)}`, file,
          (loaded, total) => show(loaded, total, false),
          () => {
            show(file.size, file.size, true);
            currentUpload = null;
            $('upload-cancel').disabled = true;
          });
        currentUpload = request.abort;
        result = await request.done;
      } catch (e) {
        notify(`${file.name} was not uploaded: ${e.message}${before()}`);
        return;
      }
      if (result.aborted) {
        const skipped = files.length - i - 1;
        notify(`Upload cancelled: ${file.name} was not uploaded${skipped ? `, nor the ${skipped} after it` : ''}`
          + before());
        return;
      }
      const failure = uploadFailure(result);
      if (failure) {
        if (failure.login) showLogin(failure.message);
        notify(`${file.name} was not uploaded: ${failure.message}${before()}`);
        return;
      }
      done.push(file.name);
    }
  } finally {
    currentUpload = null;
    state.uploading = false;
    $('upload-progress').hidden = true;
    $('upload').textContent = 'Upload files';
    const session = currentSession();
    if (session) setStatus(session.status);
  }
}

$('upload-cancel').addEventListener('click', () => {
  if (currentUpload) currentUpload();
});

// leaving or reloading the page would cut an upload off: ask first
window.addEventListener('beforeunload', (unload) => {
  if (!state.uploading) return;
  unload.preventDefault();
  unload.returnValue = '';
});

$('upload').addEventListener('click', () => {
  if (!currentSession()) return;
  $('upload-files').value = '';
  const dialog = $('upload-dialog');
  dialog.returnValue = 'cancel';
  dialog.showModal();
});

$('upload-dialog').addEventListener('close', () => {
  if ($('upload-dialog').returnValue !== 'upload') return;
  uploadFiles([...$('upload-files').files], $('upload-folder').value);
});

// files dropped on the conversation go to the top of the workspace
$('transcript').addEventListener('dragover', (drag) => {
  if (!currentSession() || $('upload').disabled || !drag.dataTransfer.types.includes('Files')) return;
  drag.preventDefault();
  $('transcript').classList.add('dropping');
});
$('transcript').addEventListener('dragleave', () => $('transcript').classList.remove('dropping'));
$('transcript').addEventListener('drop', (drop) => {
  $('transcript').classList.remove('dropping');
  if (!currentSession() || $('upload').disabled) return;
  drop.preventDefault();
  uploadFiles([...drop.dataTransfer.files], '');
});

// ---- container metrics ----------------------------------------------------

function formatBytes(bytes) {
  if (bytes === null || bytes === undefined) return 'n/a';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
}

// "8.0 GiB, 2 CPUs", or "no limits", from a session's resources.
function resourcesText(resources) {
  const parts = [resources.memoryBytes ? formatBytes(resources.memoryBytes) : '',
    resources.cpus ? `${resources.cpus} CPUs` : ''].filter(Boolean);
  return parts.length ? parts.join(', ') : 'no limits';
}

function formatDuration(seconds) {
  if (seconds === null || seconds === undefined) return 'n/a';
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = seconds % 60;
  return h ? `${h}h ${m}m` : m ? `${m}m ${s}s` : `${s}s`;
}

function showMetrics(metrics) {
  const memory = metrics.memoryUsageBytes !== null && metrics.memoryUsageBytes !== undefined
    ? `${formatBytes(metrics.memoryUsageBytes)} of ${formatBytes(metrics.memoryLimitBytes)}`
      + (metrics.memoryLimitBytes ? ` (${(100 * metrics.memoryUsageBytes / metrics.memoryLimitBytes).toFixed(1)}%)` : '')
    : 'n/a';
  const rows = [
    ['State', metrics.state || 'n/a'],
    ['Uptime', formatDuration(metrics.uptimeSeconds)],
    ['CPU', metrics.cpuPercent === null || metrics.cpuPercent === undefined ? 'n/a' : `${metrics.cpuPercent}%`],
    ['Memory', memory],
    ['Processes', metrics.pids === null || metrics.pids === undefined ? 'n/a' : String(metrics.pids)],
    ['Network in / out', `${formatBytes(metrics.networkRxBytes)} / ${formatBytes(metrics.networkTxBytes)}`],
    ['Disk read / write', `${formatBytes(metrics.blockReadBytes)} / ${formatBytes(metrics.blockWriteBytes)}`],
    ['Container', `${metrics.containerId || ''} · ${metrics.image || ''}`],
  ];
  $('metrics-list').replaceChildren(...rows.flatMap(([name, value]) => [el('dt', '', name), el('dd', '', value)]));
  $('metrics-updated').textContent = 'updated ' + new Date().toLocaleTimeString();
}

async function loadMetrics() {
  const sessionPath = sessionApi('/metrics');
  try {
    const metrics = await api('GET', sessionPath);
    // the user may have moved on while Docker was sampling
    if (!$('metrics').hidden && sessionApi('/metrics') === sessionPath) showMetrics(metrics);
  } catch (e) {
    $('metrics-updated').textContent = 'unavailable: ' + e.message;
  }
}

// Docker samples for a second or two, so every 5 s is plenty; nothing is fetched while the panel is closed.
function scheduleMetrics() {
  clearTimeout(state.metricsTimer);
  state.metricsTimer = setTimeout(async () => {
    if ($('metrics').hidden) return;
    await loadMetrics();
    if (!$('metrics').hidden) scheduleMetrics();
  }, 5000);
}

function hideMetrics() {
  clearTimeout(state.metricsTimer);
  state.metricsTimer = null;
  $('metrics').hidden = true;
  $('metrics-toggle').classList.remove('active');
}

$('metrics-toggle').addEventListener('click', async () => {
  if (!$('metrics').hidden) {
    hideMetrics();
    return;
  }
  $('metrics').hidden = false;
  $('metrics-toggle').classList.add('active');
  $('metrics-list').replaceChildren();
  $('metrics-updated').textContent = 'sampling…';
  await loadMetrics();
  scheduleMetrics();
});

// Only the owner (or an admin) may change this; the server says so otherwise.
$('share').addEventListener('click', async () => {
  const session = currentSession();
  if (!session) return;
  const answer = window.prompt('Share this session with (user names, comma separated; empty for nobody). '
    + 'They can prompt the agent, answer its permission requests and see everything it has, '
    + 'including the secrets the session was given.', (session.sharedWith || []).join(', '));
  if (answer === null) return;
  const users = answer.split(',').map((name) => name.trim()).filter((name) => name);
  try {
    await api('PUT', sessionApi('/sharing'), { users });
    refreshSessions();
  } catch (e) {
    notify(e.message);
  }
});

// ---- refreshing secrets ----------------------------------------------------
// For credentials that expire (a GitHub token): the UI app sends the values its secrets file has now for the
// secrets a session was created with. No value comes through this page; only the owner (or an admin) may.

function sessionPath(session, subPath) {
  const base = session.server ? `/servers/${encodeURIComponent(session.server)}` : '';
  return `${base}/sessions/${encodeURIComponent(session.id)}${subPath || ''}`;
}

// Returns the names the secrets file does not have (they stay as they were in the session).
async function refreshSecretsOf(session) {
  const response = await call('PUT', sessionPath(session, '/secrets'));
  const missing = response.headers.get('X-BobCrew-Missing-Secrets');
  return missing ? missing.split(',') : [];
}

$('refresh-secrets').addEventListener('click', async () => {
  const session = currentSession();
  if (!session) return;
  const button = $('refresh-secrets');
  button.disabled = true;
  try {
    const missing = await refreshSecretsOf(session);
    if (missing.length) {
      notify(`Refreshed, except these, which are not in ~/.bobcrew/secrets.json and stay as they were: ${missing.join(', ')}`);
    }
  } catch (e) {
    notify(e.message);
  } finally {
    setStatus(state.status);
  }
});

$('refresh-all-secrets').addEventListener('click', async () => {
  await refreshSessions();
  const mine = state.sessions.filter((session) => session.owner === state.user
    && (session.status === 'IDLE' || session.status === 'RUNNING') && session.secrets && session.secrets.length);
  if (!mine.length) {
    notify('You have no open session with secrets.');
    return;
  }
  const button = $('refresh-all-secrets');
  button.disabled = true;
  const failed = [];
  const missing = new Set();
  for (const session of mine) {
    try {
      (await refreshSecretsOf(session)).forEach((name) => missing.add(name));
    } catch (e) {
      failed.push(`${session.title || session.id}: ${e.message}`);
    }
  }
  button.disabled = false;
  notify(`Refreshed the secrets of ${mine.length - failed.length} of your ${mine.length} open sessions.`
    + (missing.size ? ` Not in ~/.bobcrew/secrets.json, left as they were: ${[...missing].join(', ')}.` : '')
    + (failed.length ? ` Failed: ${failed.join('; ')}` : ''));
});

$('refresh-user-profile').addEventListener('click', async () => {
  const session = currentSession();
  if (!session) return;
  const button = $('refresh-user-profile');
  button.disabled = true;
  try {
    await api('PUT', sessionPath(session, '/userprofile'));
  } catch (e) {
    notify(e.message);
  } finally {
    setStatus(state.status);
  }
});

$('close').addEventListener('click', () => {
  if (!currentSession()) return;
  const dialog = $('close-dialog');
  dialog.returnValue = 'cancel';
  dialog.showModal();
});

$('close-dialog').addEventListener('close', async () => {
  const choice = $('close-dialog').returnValue;
  const session = currentSession();
  if ((choice !== 'close' && choice !== 'archive') || !session) return;
  const keep = choice === 'archive';
  try {
    await api('DELETE', sessionApi(keep ? '?archive=true' : ''));
  } catch (e) {
    notify(e.message); // the session is still open
    return;
  }
  resetView();
  state.current = null;
  history.replaceState(null, '', '#');
  $('session-header').hidden = true;
  $('prompt-form').hidden = true;
  $('transcript').replaceChildren(el('p', '', keep ? 'Session closed and archived.' : 'Session closed.'));
  refreshSessions();
  if (keep) {
    await refreshArchives();
    $('archived').open = true;
    const archived = state.archives.find((a) => a.id === session.id && a.server === session.server);
    if (archived) showArchive(archived);
  }
});

// ---- archived sessions (read-only) -----------------------------------------
// Closing a session can keep its transcript on its server. The page lists those the user may read, shows one as
// the live transcript would be (from the same events, all at once), exports it, and deletes it.

function archiveApi(archived, subPath) {
  const base = archived.server ? `/servers/${encodeURIComponent(archived.server)}/archives` : '/archives';
  return `${base}/${encodeURIComponent(archived.id)}${subPath || ''}`;
}

async function refreshArchives() {
  // tagged with their server's name as sessions are, so that they are reached through it the same way
  const servers = state.servers.length ? state.servers.map((s) => s.name) : [''];
  const lists = await Promise.all(servers.map(async (server) => {
    try {
      const res = await api('GET', server ? `/servers/${encodeURIComponent(server)}/archives` : '/archives');
      return (res || []).map((a) => ({ ...a, server }));
    } catch (e) {
      return [];
    }
  }));
  state.archives = lists.flat();
  const list = $('archives');
  if (!state.archives.length) {
    list.replaceChildren(el('li', 'empty', 'None. Choose "Close and archive" when closing a session to keep it here.'));
    return;
  }
  list.replaceChildren();
  let group = null;
  for (const archived of state.archives) {
    if (state.servers.length > 1 && archived.server !== group) {
      group = archived.server;
      list.append(el('li', 'server-group-header', group));
    }
    const selected = state.archive && state.archive.id === archived.id && state.archive.server === archived.server;
    const item = el('li', selected ? 'selected' : '');
    item.append(el('span', 'name', archived.title || archived.id),
      el('span', 'sub', `${formatWhen(archived.archivedAt)} · ${archived.owner}`));
    item.title = `Archived by ${archived.archivedBy}; ${archived.eventCount} events`;
    item.addEventListener('click', () => showArchive(archived));
    list.append(item);
  }
}

function formatWhen(time) {
  const date = new Date(time);
  return Number.isNaN(date.getTime()) ? String(time) : date.toLocaleString();
}

async function showArchive(archived) {
  let events;
  try {
    events = await api('GET', archiveApi(archived, '/events'));
  } catch (e) {
    notify(e.message);
    refreshArchives();
    return;
  }
  resetView();
  state.current = null;
  state.archive = archived;
  history.replaceState(null, '', '#');
  document.querySelector('main').classList.add('archived-view');
  showHeader(archived);
  $('session-meta').textContent += ` · archived ${formatWhen(archived.archivedAt)} by ${archived.archivedBy}`;
  for (const event of events || []) {
    state.events.push(event);
    render(event);
  }
  // nothing in it can be answered or sent any more
  for (const options of $('transcript').querySelectorAll('.card.permission .options')) options.remove();
  const badge = $('session-status');
  badge.textContent = 'archived';
  badge.className = 'badge archived';
  $('prompt-form').hidden = true;
  const mayManage = archived.owner === state.user || $('admin-badge').hidden === false;
  $('delete-archive').disabled = !mayManage;
  $('resume-archive').disabled = !mayManage || !archived.resumable;
  $('resume-archive').title = archived.resumable
    ? 'Open this session again in a new container, with its conversation; the repository is cloned again (owner or admin only)'
    : 'This session was archived without its agent\'s record of the conversation, so it can be read, not resumed';
  refreshSessions();
  refreshArchives();
}

function leaveArchive() {
  state.archive = null;
  document.querySelector('main').classList.remove('archived-view');
}

// The agent stopped (its container ended): start the same container again and go on with the conversation. The
// UI app gives the session its secrets again, from ~/.bobcrew/secrets.json.
$('restart').addEventListener('click', async () => {
  const session = currentSession();
  if (!session) return;
  const button = $('restart');
  button.disabled = true;
  button.textContent = 'Restarting…';
  try {
    const response = await call('POST', sessionApi('/restart'));
    const missing = response.headers.get('X-BobCrew-Missing-Secrets');
    if (missing) notify(`Restarted without these secrets, which are not in ~/.bobcrew/secrets.json: ${missing}`);
  } catch (e) {
    notify(e.message);
  } finally {
    button.disabled = false;
    button.textContent = 'Restart';
    refreshSessions();
  }
});

// An archived session opens again, with the same id, in a new container; its archive goes.
$('resume-archive').addEventListener('click', async () => {
  const archived = state.archive;
  if (!archived) return;
  const button = $('resume-archive');
  button.disabled = true;
  button.textContent = 'Resuming…';
  let session;
  try {
    const response = await call('POST', archiveApi(archived, '/resume'));
    session = await response.json();
    const missing = response.headers.get('X-BobCrew-Missing-Secrets');
    if (missing) notify(`Resumed without these secrets, which are not in ~/.bobcrew/secrets.json: ${missing}`);
  } catch (e) {
    notify(e.message);
    button.disabled = false;
    button.textContent = 'Resume';
    return;
  }
  button.textContent = 'Resume';
  leaveArchive();
  await refreshSessions();
  refreshArchives();
  select(session.id, archived.server);
});

$('delete-archive').addEventListener('click', async () => {
  const archived = state.archive;
  if (!archived || !window.confirm(`Delete the archived session "${archived.title || archived.id}"? Its transcript `
      + 'is gone for good (export it first to keep a copy).')) return;
  try {
    await api('DELETE', archiveApi(archived));
  } catch (e) {
    notify(e.message);
    return;
  }
  resetView();
  leaveArchive();
  $('session-header').hidden = true;
  $('transcript').replaceChildren(el('p', '', 'Archived session deleted.'));
  refreshArchives();
});

$('archived').addEventListener('toggle', () => { if ($('archived').open) refreshArchives(); });

// manifests can be added while the page is open; look again when the user starts a new session
$('new-title').addEventListener('focus', () => refreshRoles());

// ---- roles view (read-only) ----------------------------------------------

function hideRoles() {
  document.querySelector('main').classList.remove('showing-roles');
  $('roles-view').hidden = true;
}

async function showRoles() {
  hideMetrics();
  document.querySelector('main').classList.add('showing-roles');
  $('roles-view').hidden = false;
  $('role-name').textContent = '';
  $('role-description').textContent = '';
  $('role-manifest').textContent = '';
  await refreshRoles();
  const list = $('roles-list');
  if (!state.roles.length) {
    list.replaceChildren(el('li', '', 'No roles found.'));
    return;
  }
  list.replaceChildren(...state.roles.map((role) => {
    const item = el('li');
    item.append(el('span', 'name', role.name), el('span', 'sub', role.description || role.id));
    item.addEventListener('click', () => showRole(role.id, item));
    return item;
  }));
  showRole(state.roles[0].id, list.firstElementChild);
}

// Everything a role's manifest sets, as [label, value] pairs, for the roles view and the role dialog.
function roleFacts(role) {
  return [
    ['Image', role.image || "the server's default"],
    ["Secrets passed from this computer's secrets.json", role.secrets && role.secrets.length ? role.secrets.join(', ') : 'none'],
    ['Repository cloned into the workspace', role.repository || 'none'],
    ...(role.repository ? [['Branch', role.branch || "the repository's default"]] : []),
    ['Capabilities (privileged container)', role.capabilities && role.capabilities.length ? role.capabilities.join(', ') : 'none'],
    ['Memory', role.memory || "the server's default"],
    ['CPUs', role.cpus ? String(role.cpus) : "the server's default"],
  ];
}

async function showRole(id, item) {
  for (const other of $('roles-list').children) other.classList.remove('selected');
  item.classList.add('selected');
  try {
    const role = await api('GET', `/roles/${encodeURIComponent(id)}`);
    $('role-name').textContent = `${role.name} (${role.id})`;
    $('role-description').textContent = [role.description,
      ...roleFacts(role).map(([label, value]) => `${label}: ${value}`)].filter(Boolean).join(' · ');
    $('role-manifest').textContent = role.manifest;
  } catch (e) {
    notify(e.message);
  }
}

// The dialog next to the role list: the selected role's settings and its manifest as written.
$('role-info').addEventListener('click', async () => {
  const id = $('new-role').value;
  if (!id) return;
  try {
    const role = await api('GET', `/roles/${encodeURIComponent(id)}`);
    $('role-dialog-name').textContent = `${role.name} (${role.id})`;
    $('role-dialog-description').textContent = role.description || '';
    $('role-dialog-facts').replaceChildren(...roleFacts(role)
      .flatMap(([label, value]) => [el('dt', '', label), el('dd', '', value)]));
    $('role-dialog-manifest').textContent = role.manifest;
    $('role-dialog').showModal();
  } catch (e) {
    notify(e.message);
  }
});

$('show-roles').addEventListener('click', () => showRoles());
$('hide-roles').addEventListener('click', () => hideRoles());

(async function start() {
  try {
    state.ci = (await api('GET', '/ci')).enabled;
  } catch (e) { /* an older UI: no CI mode */ }
  if (state.ci) {
    document.body.classList.add('ci-mode');
    $('ci-badge').hidden = false;
  }
  let login = { enabled: false, loggedIn: false };
  try {
    login = await api('GET', '/login');
  } catch (e) { /* an older UI: no login */ }
  if (login.enabled && !login.loggedIn) {
    showLogin('Log in to use bob-crew.');
    return;
  }
  $('logout').hidden = !login.enabled;
  await refreshServers();
  try {
    const me = await api('GET', '/me');
    state.user = me.user;
    $('me').textContent = me.user;
    $('admin-badge').hidden = !me.admin;
  } catch (e) {
    notify(e.message);
  }
  if (state.loginNeeded) return;
  refreshRoles();
  refreshServerLimits();
  refreshArchives();
  await refreshSessions();
  const linked = location.hash.slice(1);
  if (linked) {
    const [sServer, sId] = linked.includes(':') ? linked.split(':', 2) : [null, linked];
    const match = state.sessions.find((s) => s.id === (sId || linked) && (!sServer || s.server === sServer))
        || state.sessions.find((s) => s.id === linked);
    if (match) select(match.id, match.server);
  }
  setInterval(refreshSessions, 5000);
})();
