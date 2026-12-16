const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const sandbox = vm.createContext({URL, Blob, fetch, setTimeout});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension/chunks.js'), 'utf8'), sandbox);
const chunks = sandbox.EmbyChunks;

const recipe = overrides => ({
  url: 'https://media.test/emby/Videos/42/stream?Static=true&api_key=SECRET',
  serverAddress: 'https://media.test',
  accessToken: 'TOKEN',
  container: 'mkv',
  ...overrides,
});

function memoryStore(preloaded = new Map(), meta = null) {
  const parts = new Map(preloaded);
  return {
    existingIndexes: async (track, expected) => {
      if (!meta || meta.total !== expected.total || meta.etag !== expected.etag || meta.chunkSize !== expected.chunkSize) {
        parts.clear();
        return new Map();
      }
      const map = new Map();
      for (const [idx, blob] of parts.entries()) map.set(idx, blob.size);
      return map;
    },
    put: async (track, index, blob) => parts.set(index, blob),
    assemble: async (track, count) => {
      const result = [];
      for (let i = 0; i < count; i++) { assert.ok(parts.has(i)); result.push(parts.get(i)); }
      return new Blob(result);
    },
  };
}

function rangeReply(data, options, overrides = {}) {
  const [, startText, endText] = options.headers.Range.match(/^bytes=(\d+)-(\d+)$/);
  const start = Number(startText);
  const end = Math.min(Number(endText), data.length - 1);
  return new Response(data.subarray(start, end + 1), {
    status: 206,
    headers: {
      'Content-Range': `bytes ${start}-${end}/${data.length}`,
      ETag: '"original"',
      ...overrides,
    },
  });
}

function downloader(fetcher, options = {}, metadata = {}) {
  return new chunks.Downloader(recipe(metadata), {fetcher, store: memoryStore(), sleep: async () => {}, ...options});
}

test('permission patterns omit ports while credentials stay on exact origin', () => {
  assert.equal(chunks.serverPattern('http://media.test:8096/emby'), 'http://media.test/*');
  assert.throws(() => chunks.safeUrl('http://media.test:8097/file', 'http://media.test:8096/', 'http://media.test:8096'));
  assert.throws(() => chunks.safeUrl('https://evil.test/file', 'https://media.test', 'https://media.test'));
});

test('reassembles original bytes despite out-of-order responses with identity encoding', async () => {
  const data = Buffer.from('0123456789abcdefghijklmnopqrstuvwxyz');
  const calls = [];
  const result = await downloader(async (url, options) => {
    calls.push({url, options});
    if (options.headers.Range === 'bytes=8-15') await new Promise(resolve => setTimeout(resolve, 15));
    return rangeReply(data, options);
  }, {}, {expectedSize: data.length}).ranged(8);

  assert.equal(await result.video.text(), data.toString());
  assert.equal(result.extension, 'mkv');
  for (const [index, call] of calls.entries()) {
    assert.ok(!call.url.includes('SECRET'));
    assert.equal(call.options.headers['X-Emby-Token'], 'TOKEN');
    assert.equal(call.options.headers['Accept-Encoding'], 'identity');
    assert.equal(call.options.redirect, 'error');
    if (index > 0) assert.equal(call.options.headers['If-Range'], '"original"');
  }
});

test('resumes from cached chunks when strong ETag and total match', async () => {
  const data = Buffer.from('0123456789abcdefghijklmn');
  const preloaded = new Map([
    [0, new Blob([data.subarray(0, 8)])],
    [1, new Blob([data.subarray(8, 16)])],
  ]);
  const store = memoryStore(preloaded, {total: data.length, etag: '"original"', chunkSize: 8});
  const rangesRequested = [];
  const result = await downloader(async (_, options) => {
    rangesRequested.push(options.headers.Range);
    return rangeReply(data, options);
  }, {store}).ranged(8);

  assert.equal(await result.video.text(), data.toString());
  assert.deepEqual(rangesRequested, ['bytes=0-7', 'bytes=16-23']);
});

test('refuses compressed media responses', async () => {
  const data = Buffer.from('0123456789abcdef');
  await assert.rejects(
    downloader(async (_, options) => rangeReply(data, options, {'Content-Encoding': 'gzip'})).ranged(8),
  );
});

test('retries transient errors and truncated bodies before assembly', async () => {
  let calls = 0;
  const data = Buffer.from('original');
  const result = await downloader(async (_, options) => {
    calls++;
    if (calls === 1) return new Response('', {status: 503});
    if (calls === 2) return new Response('orig', {status: 206, headers: {'Content-Range': 'bytes 0-7/8'}});
    return rangeReply(data, options);
  }).ranged(8);
  assert.equal(await result.video.text(), 'original');
  assert.equal(calls, 3);
});

test('changed totals, changed ETag, or 401/403 abort immediately', async () => {
  for (const status of [401, 403]) {
    let calls = 0;
    await assert.rejects(downloader(async () => { calls++; return new Response('', {status}); }).ranged(8));
    assert.equal(calls, 1);
  }
  const data = Buffer.from('original-file');
  for (const changed of [{'Content-Range': 'bytes 8-12/99'}, {ETag: '"changed"'}]) {
    await assert.rejects(downloader(async (_, options) => rangeReply(data, options,
      options.headers.Range.startsWith('bytes=0-') ? {} : changed)).ranged(8));
  }
});
