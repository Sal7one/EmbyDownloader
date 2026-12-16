const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const sandbox = vm.createContext({URL});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension/core.js'), 'utf8'), sandbox);
const core = sandbox.EmbyDownload;

const base = () => ({
  status: 'ready',
  itemId: '42',
  mediaSourceId: 'alternate',
  title: 'Sample Film',
  container: 'mkv',
  serverAddress: 'https://media.example.test/proxy/emby',
  accessToken: 'secret-test-token',
  downloadUrl: 'https://media.example.test/proxy/emby/Videos/42/stream?Static=true&api_key=secret-test-token&MediaSourceId=alternate',
  subtitles: [{index: 3, language: 'ar', label: 'Arabic', forced: true, external: true, deliveryUrl: '/Videos/42/alternate/Subtitles/3/0/Stream.srt?api_key=secret-test-token'}],
  pictureSubtitleCount: 1,
});

test('downloads the full original selected version with auth in a header only', () => {
  const options = core.downloadOptions(base());
  assert.equal(options.url, 'https://media.example.test/proxy/emby/Videos/42/stream?Static=true&MediaSourceId=alternate');
  assert.equal(options.headers[0].name, 'X-Emby-Token');
  assert.equal(options.headers[0].value, 'secret-test-token');
  assert.equal(options.filename, 'Sample Film.mkv');
  assert.equal(options.saveAs, true);
  assert.equal(options.allowHttpErrors, false);
  assert.equal(options.conflictAction, 'uniquify');
});

test('local HTTP servers and private browsing downloads are supported', () => {
  const snapshot = {
    ...base(),
    serverAddress: 'http://127.0.0.1:8096',
    downloadUrl: 'http://127.0.0.1:8096/emby/Videos/42/stream?Static=true&MediaSourceId=alternate',
  };
  assert.equal(core.downloadOptions(snapshot, true).incognito, true);
});

test('rejects playlists, segments, mismatched items, and foreign hosts', () => {
  for (const downloadUrl of [
    'https://media.example.test/Videos/42/master.m3u8',
    'https://media.example.test/Videos/42/hls/1.ts',
    'https://media.example.test/Videos/99/stream?Static=true&MediaSourceId=alternate',
    'https://evil.example.test/Videos/42/stream?Static=true&MediaSourceId=alternate',
    'file:///Videos/42/stream',
    'https://user:password@media.example.test/Videos/42/stream?Static=true&MediaSourceId=alternate',
  ]) {
    assert.throws(() => core.downloadOptions({...base(), downloadUrl}));
  }
});

test('rejects transcoding, partial offsets, duplicate static flags, and wrong versions', () => {
  for (const query of [
    'Static=false&MediaSourceId=alternate',
    'MediaSourceId=alternate',
    'Static=true&MediaSourceId=other',
    'Static=true&Static=false&MediaSourceId=alternate',
    'Static=true&MediaSourceId=alternate&StartTimeTicks=1000000',
  ]) {
    assert.throws(() => core.downloadOptions({...base(), downloadUrl: `https://media.example.test/emby/Videos/42/stream?${query}`}));
  }
});

test('rejects unavailable playback and missing or injected credentials', () => {
  assert.throws(() => core.downloadOptions({...base(), status: 'forbidden'}));
  for (const accessToken of ['', null, 'x\r\nInjected: header']) {
    assert.throws(() => core.downloadOptions({...base(), accessToken}));
  }
});

test('public snapshots strip credentials, server URLs, and delivery URLs while preserving subtitle summaries', () => {
  const pub = core.publicSnapshot({...base(), Path: '/private/video.mkv'});
  const serialized = JSON.stringify(pub);
  assert.ok(!serialized.includes('secret-test-token'));
  assert.ok(!serialized.includes('example.test'));
  assert.ok(!serialized.includes('/private'));
  assert.equal(pub.subtitles.length, 1);
  assert.equal(pub.subtitles[0].canonicalLanguage, 'ara');
  assert.equal(pub.pictureSubtitleCount, 1);
});

test('filenames handle path traversal, reserved names, controls, Arabic text, and subtitle sidecars', () => {
  assert.equal(core.filename('../../Film: "Test"?', 'mp4'), 'Film Test.mp4');
  assert.equal(core.filename('CON', 'mp4'), '_CON.mp4');
  assert.equal(core.filename('فيلم جديد', 'mkv'), 'فيلم جديد.mkv');
  assert.equal(core.filename('..', 'webm'), 'Emby video.webm');
  assert.equal(core.filename('Film', 'm3u8'), 'Film');
  assert.equal(core.filename('Film', 'mp4,mov'), 'Film.mp4');
  assert.equal(core.subtitleFilename('Demo Show - S01E02', {index: 4, language: 'ar-sa', forced: true}), 'Demo Show - S01E02.ara.forced.4.srt');
});

test('strips all case variants of credential query parameters', () => {
  const snapshot = {...base(), downloadUrl: base().downloadUrl + '&X-Emby-Token=another&Access_Token=hidden'};
  const result = core.downloadOptions(snapshot);
  assert.ok(!result.url.includes('hidden'));
  assert.ok(!result.url.includes('another'));
  assert.equal(core.withoutTokenPath('/Videos/1/2/Subtitles/3/0/Stream.srt?api_key=abc&foo=1'), '/Videos/1/2/Subtitles/3/0/Stream.srt?foo=1');
  assert.equal(core.withoutTokenPath('//evil.test/x.srt'), '');
});
