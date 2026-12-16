const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const root = path.resolve(__dirname, '../extension');
const manifest = JSON.parse(fs.readFileSync(path.join(root, 'manifest.json'), 'utf8'));

assert.equal(manifest.manifest_version, 3);
assert.deepEqual(manifest.host_permissions, ['https://app.emby.media/*']);
assert.deepEqual(manifest.browser_specific_settings.gecko.data_collection_permissions.required, ['none']);

const referenced = [
  ...manifest.background.scripts,
  ...manifest.content_scripts.flatMap(c => c.js),
  manifest.action.default_popup,
  ...Object.values(manifest.icons),
  'chunk.html',
  'chunk.css',
  'popup.css',
];

for (const file of referenced) {
  assert.ok(fs.existsSync(path.join(root, file)), `Missing packaged file: ${file}`);
}

for (const file of fs.readdirSync(root).filter(f => f.endsWith('.js'))) {
  new vm.Script(fs.readFileSync(path.join(root, file), 'utf8'), {filename: file});
}

for (const page of [manifest.action.default_popup, 'chunk.html']) {
  const html = fs.readFileSync(path.join(root, page), 'utf8');
  assert.ok(!/<script[^>]+src=["']https?:/i.test(html), `External script in ${page}`);
  assert.ok(!/\son[a-z]+\s*=/i.test(html), `Inline event handler in ${page}`);
  assert.ok(!html.includes('\u2014'), `Em dash found in ${page}`);
  for (const [, file] of html.matchAll(/(?:src|href)=["']([^"']+)["']/g)) {
    assert.ok(fs.existsSync(path.join(root, file)), `Missing resource ${file} referenced by ${page}`);
  }
}

console.log('Manifest, packaged references, script syntax, CSP, and extension page checks passed.');
