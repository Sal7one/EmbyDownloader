const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function setup({fetcher} = {}) {
  let listener;
  const state = {
    sessionStored: {},
    localStored: {},
    downloads: [],
    tabs: [],
    companionCalls: [],
    snapshot: {
      status: 'ready',
      itemId: '42',
      mediaSourceId: 'version',
      title: 'Sample Film',
      container: 'mp4',
      context: 'playback',
      serverId: 'server-1',
      accessToken: 'emby-secret-token',
      serverAddress: 'http://server.test:8096',
      downloadUrl: 'http://server.test:8096/emby/Videos/42/stream?Static=true&api_key=emby-secret-token&MediaSourceId=version',
      chunkRecipe: {kind: 'range', url: 'http://server.test:8096/emby/Videos/42/stream?Static=true&api_key=emby-secret-token'},
      subtitles: [{index: 3, language: 'ar', label: 'Arabic', forced: false, external: false}],
      pictureSubtitleCount: 0,
    },
  };

  const defaultFetcher = async (url, opts) => {
    if (url.includes('/Subtitles/3/')) {
      return new Response('\uFEFF00:00:01.000 --> 00:00:02.000\nمرحبا\n', {status: 200});
    }
    state.companionCalls.push({url, opts});
    return new Response(JSON.stringify({id: 'job-1', state: 'QUEUED'}), {status: 202});
  };

  const browser = {
    runtime: {id: 'test-addon', getURL: p => `moz-extension://test/${p}`, onMessage: {addListener: f => { listener = f; }}},
    scripting: {executeScript: async () => [{result: state.snapshot}]},
    tabs: {
      get: async () => ({incognito: false}),
      create: async options => { state.tabs.push(options); return {id: 2}; },
    },
    storage: {
      session: {
        get: async () => structuredClone(state.sessionStored),
        set: async value => { state.sessionStored = structuredClone(value); },
      },
      local: {
        get: async () => structuredClone(state.localStored),
        set: async value => { state.localStored = structuredClone(value); },
      },
    },
    downloads: {
      download: async opts => { state.downloads.push(opts); return state.downloads.length; },
      search: async () => [{state: 'in_progress', bytesReceived: 10, totalBytes: 100, url: 'SECRET-URL', error: undefined}],
      pause: async () => {},
      resume: async () => {},
      cancel: async () => {},
    },
  };

  const objectUrls = [];
  const fakeURL = class extends URL {
    static createObjectURL(blob) {
      const id = `blob:moz-extension://test/${objectUrls.length}`;
      objectUrls.push(blob);
      return id;
    }
    static revokeObjectURL() {}
  };

  const context = vm.createContext({
    browser,
    URL: fakeURL,
    URLSearchParams,
    Blob,
    fetch: fetcher || defaultFetcher,
    setTimeout,
  });
  for (const file of ['core.js', 'subrip.js', 'companion.js', 'emby.js', 'background.js']) {
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension', file), 'utf8'), context);
  }
  const popupSender = {id: 'test-addon', url: 'moz-extension://test/popup.html'};
  return {state, objectUrls, send: (message, override = popupSender) => listener(message, override)};
}

const expected = {itemId: '42', mediaSourceId: 'version'};

test('sanitizes STATUS, stored records, and RECENT', async () => {
  const {state, send} = setup();
  const status = await send({type: 'STATUS', tabId: 1});
  assert.ok(!JSON.stringify(status).includes('emby-secret-token'));
  assert.equal((await send({type: 'DOWNLOAD', tabId: 1, expected})).ok, true);
  assert.equal(state.downloads[0].headers[0].value, 'emby-secret-token');
  assert.ok(!JSON.stringify(state.sessionStored).includes('emby-secret-token'));
  assert.ok(!JSON.stringify(await send({type: 'RECENT'})).includes('SECRET-URL'));
});

test('downloads cleaned SubRip subtitle without exposing Emby token in blob URL', async () => {
  const {state, objectUrls, send} = setup();
  const res = await send({type: 'SUBTITLE', tabId: 1, expected, trackIndex: 3});
  assert.equal(res.ok, true);
  assert.equal(res.fileName, 'Sample Film.ara.3.srt');
  assert.equal(await objectUrls[0].text(), '1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n\n');
  assert.equal(state.downloads[0].filename, 'Sample Film.ara.3.srt');
});

test('companion server handoff sends itemId and sourceId without ever forwarding browser Emby token', async () => {
  const {state, send} = setup();
  await send({type: 'SAVE_SETTINGS', settings: {companionUrl: 'http://127.0.0.1:8080', companionApiToken: 'svc-tok', companionUserId: 'owner'}});
  const res = await send({type: 'SEND_TO_SERVER', tabId: 1, expected});
  assert.equal(res.ok, true);
  assert.equal(state.companionCalls.length, 1);
  assert.equal(state.companionCalls[0].url, 'http://127.0.0.1:8080/api/emby/jobs');
  assert.equal(state.companionCalls[0].opts.headers.Authorization, 'Bearer svc-tok');
  assert.ok(!JSON.stringify(state.companionCalls[0]).includes('emby-secret-token'));
});

test('rejects untrusted senders, stale buttons, and unauthorized CHUNK_SOURCE callers', async () => {
  const {state, send} = setup();
  assert.equal(send({type: 'DOWNLOAD', tabId: 1, expected}, {id: 'evil', url: 'https://evil.test'}), undefined);
  assert.equal((await send({type: 'DOWNLOAD', tabId: 1, expected: {...expected, itemId: 'old'}})).ok, false);
  assert.equal(send({type: 'CHUNK_SOURCE', tabId: 1, expected}), undefined);
  const chunkSender = {id: 'test-addon', url: 'moz-extension://test/chunk.html?tab=1'};
  assert.equal((await send({type: 'CHUNK_SOURCE', tabId: 1, expected}, chunkSender)).snapshot.accessToken, 'emby-secret-token');
  assert.equal(state.downloads.length, 0);
});
