'use strict';

// Fenced code blocks (``` or ~~~, as in Markdown) in agent and user text: shown as code, each with its language
// and a button that copies its contents. Everything else stays plain text with its links. Code goes in with
// textContent only, never as HTML.

// An opening fence: up to 3 spaces, 3 or more backticks or tildes, then an optional language (info string).
const FENCE_OPEN = /^ {0,3}(`{3,}|~{3,})[ \t]*([^`\s]*)[^`]*$/;

// Splits text into [{type: 'text', text}] and [{type: 'code', lang, code, closed}] segments, in order. A fence
// closes with a line of the same character, at least as long. A block that is still open at the end (a message
// still streaming in) is a code block up to the end, with closed false. The line breaks around a block belong to
// it, so the text segments do not start or end with a blank line the block already makes.
function codeSegments(text) {
  const segments = [];
  const lines = text.split('\n');
  let plain = [];
  let i = 0;
  const flush = () => {
    if (plain.length) segments.push({ type: 'text', text: plain.join('\n') });
    plain = [];
  };
  while (i < lines.length) {
    const open = FENCE_OPEN.exec(lines[i]);
    if (!open) {
      plain.push(lines[i]);
      i++;
      continue;
    }
    const fence = open[1];
    const close = new RegExp('^ {0,3}' + (fence[0] === '`' ? '`' : '~') + '{' + fence.length + ',}[ \\t]*$');
    const code = [];
    let j = i + 1;
    while (j < lines.length && !close.test(lines[j])) {
      code.push(lines[j]);
      j++;
    }
    flush();
    segments.push({ type: 'code', lang: open[2] || '', code: code.join('\n'), closed: j < lines.length });
    i = j + 1;
  }
  flush();
  // a block is a box of its own: the blank lines that set it apart in the text are not needed beside it
  segments.forEach((segment, index) => {
    if (segment.type !== 'text') return;
    if (index > 0) segment.text = segment.text.replace(/^\n+/, '');
    if (index < segments.length - 1) segment.text = segment.text.replace(/\n+$/, '');
  });
  return segments.filter((segment) => segment.type === 'code' || segment.text !== '');
}

// The nodes of a message's text: plain parts through `linkify`, code blocks as a box with a copy button.
// `onCopyError` is called when the browser refuses the clipboard.
function messageNodes(text, linkify, onCopyError) {
  const nodes = [];
  for (const segment of codeSegments(text)) {
    if (segment.type === 'text') {
      nodes.push(...linkify(segment.text));
      continue;
    }
    const block = document.createElement('div');
    block.className = 'code-block';
    const header = document.createElement('div');
    header.className = 'code-header';
    const lang = document.createElement('span');
    lang.className = 'code-lang';
    lang.textContent = segment.lang || 'code';
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'code-copy';
    button.textContent = 'Copy';
    button.title = 'Copy this block to the clipboard';
    button.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText(segment.code);
        button.textContent = 'Copied';
        setTimeout(() => { button.textContent = 'Copy'; }, 1500);
      } catch (e) {
        if (onCopyError) onCopyError(e);
      }
    });
    header.append(lang, button);
    const pre = document.createElement('pre');
    const code = document.createElement('code');
    code.textContent = segment.code;
    pre.append(code);
    block.append(header, pre);
    nodes.push(block);
  }
  return nodes;
}
