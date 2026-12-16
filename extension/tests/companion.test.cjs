const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const sandbox = vm.createContext({URL});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension/companion.js'), 'utf8'), sandbox);
const companion = sandbox.EmbyCompanion;

test('normalizes companion URLs and rejects embedded credentials or queries', () => {
  assert.equal(companion.normalizeBaseUrl('http://127.0.0.1:8080/'), 'http://127.0.0.1:8080');
  assert.equal(companion.hostPattern('https://dl.example.test:8443/prefix'), 'https://dl.example.test/*');
  for (const bad of ['', 'ftp://127.0.0.1:8080', 'http://user:pass@127.0.0.1:8080', 'http://127.0.0.1:8080?x=1']) {
    assert.throws(() => companion.normalizeBaseUrl(bad));
  }
});

test('client formats requests, headers, and surfaces server error messages', async () => {
  const calls = [];
  const client = companion.createClient(
    {baseUrl: 'http://127.0.0.1:8080', apiToken: 'tok-123', userId: 'demo'},
    async (url, opts) => {
      calls.push({url, opts});
      if (url.endsWith('/health')) return new Response(JSON.stringify({status: 'ok', version: '2.0.0'}), {status: 200});
      return new Response(JSON.stringify({error: 'Connect an Emby account first'}), {status: 409});
    },
  );
  const h = await client.health();
  assert.equal(h.status, 'ok');
  assert.equal(calls[0].opts.headers.Authorization, 'Bearer tok-123');
  assert.equal(calls[0].opts.headers['X-User-Id'], 'demo');
  assert.equal(calls[0].opts.redirect, 'error');

  await assert.rejects(() => client.enqueueJob({itemId: 'item-1'}), /Connect an Emby account first/);
});
