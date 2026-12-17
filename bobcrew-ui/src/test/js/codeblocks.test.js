// Checks how fenced code blocks are found in a message:  node bobcrew-ui/src/test/js/codeblocks.test.js
// Needs Node 18 or newer. Maven runs it in the test phase (exec-maven-plugin in bobcrew-ui/pom.xml); -DskipTests skips it.
const fs = require('fs'), vm = require('vm'), path = require('path'), assert = require('assert');
const ctx = vm.createContext({});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/codeblocks.js'), 'utf8'), ctx);
const segments = (text) => JSON.parse(JSON.stringify(ctx.codeSegments(text)));
const text = (t) => ({ type: 'text', text: t });
const code = (lang, c, closed = true) => ({ type: 'code', lang, code: c, closed });

// no fence: one text segment, as it is
assert.deepStrictEqual(segments('just text\n\nmore'), [text('just text\n\nmore')]);
assert.deepStrictEqual(segments(''), []);

// a markdown block between text; the blank lines around it are not kept beside the box
assert.deepStrictEqual(segments('Here it is:\n\n```markdown\n# Title\n\n- item\n```\n\nDone.'),
  [text('Here it is:'), code('markdown', '# Title\n\n- item'), text('Done.')]);

// any language, or none; the code keeps its indentation and blank lines
assert.deepStrictEqual(segments('```\n  a\n\n  b\n```'), [code('', '  a\n\n  b')]);
assert.deepStrictEqual(segments('```java title="X.java"\nclass X {}\n```'), [code('java', 'class X {}')]);

// a longer fence holds shorter ones, as a markdown block showing code does
assert.deepStrictEqual(segments('````markdown\nUse:\n```sh\nls\n```\n````\nafter'),
  [code('markdown', 'Use:\n```sh\nls\n```'), text('after')]);
// tildes close tildes only
assert.deepStrictEqual(segments('~~~\n```\n~~~'), [code('', '```')]);

// still streaming in: the open block is code up to the end
assert.deepStrictEqual(segments('Look:\n```python\nprint(1)\npri'), [text('Look:'), code('python', 'print(1)\npri', false)]);

// inline backticks and a fence with text after it on the same line are not blocks
assert.deepStrictEqual(segments('run `ls` and ```x``` here'), [text('run `ls` and ```x``` here')]);

// two blocks in a row
assert.deepStrictEqual(segments('```a\n1\n```\n```b\n2\n```'), [code('a', '1'), code('b', '2')]);

console.log('codeblocks: all ok');
