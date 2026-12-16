const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const sandbox = vm.createContext({URL});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension/core.js'), 'utf8'), sandbox);
vm.runInContext(fs.readFileSync(path.join(__dirname, '../extension/subrip.js'), 'utf8'), sandbox);
const subrip = sandbox.EmbySubRip;

test('cleans WebVTT dot timings, BOM, missing cue numbers, blank lines, and keeps Arabic text', () => {
  const raw = '\uFEFFWEBVTT\r\n\r\n' +
    '00:01.5 --> 00:03.25 align:middle\r\n' +
    'First line\r\n\r\n' +
    'Second line\r\n\r\n' +
    '99\r\n' +
    '01:02:03.456 --> 01:02:05.789\r\n' +
    'مرحبا بالعالم\r\n';
  const cleaned = subrip.clean(raw);
  assert.equal(
    cleaned,
    '1\n00:00:01,500 --> 00:00:03,250\nFirst line\nSecond line\n\n' +
    '2\n01:02:03,456 --> 01:02:05,789\nمرحبا بالعالم\n\n',
  );
});

test('optionally strips HTML and ASS tags and drops inverted timestamps', () => {
  const raw = '1\n00:00:08,000 --> 00:00:02,000\nDrop me\n\n2\n00:00:04,000 --> 00:00:06,000\n{\\an8}<i>Clean line</i>\n';
  assert.equal(subrip.clean(raw, {stripFormattingTags: true}), '1\n00:00:04,000 --> 00:00:06,000\nClean line\n\n');
});

test('uses 3-tier subtitle fallback and strips tokens from DeliveryUrl', async () => {
  const visited = [];
  const track = {
    index: 7,
    language: 'ar',
    deliveryUrl: '/Videos/10/src1/Subtitles/7/External.vtt?api_key=SECRET-TOKEN',
  };
  const fetcher = async (url, options) => {
    visited.push({url, headers: options.headers, redirect: options.redirect});
    if (visited.length < 3) return new Response('', {status: 404});
    return new Response('WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nFallback cue\n', {status: 200});
  };
  const out = await subrip.fetchCleanedSubtitle({
    serverAddress: 'https://media.example.test/emby',
    accessToken: 'HEADER-TOKEN',
    itemId: '10',
    sourceId: 'src1',
    track,
    fetcher,
  });
  assert.equal(visited.length, 3);
  assert.equal(visited[0].url, 'https://media.example.test/emby/Videos/10/src1/Subtitles/7/Stream.srt');
  assert.equal(visited[1].url, 'https://media.example.test/emby/Videos/10/src1/Subtitles/7/0/Stream.srt');
  assert.equal(visited[2].url, 'https://media.example.test/emby/Videos/10/src1/Subtitles/7/External.vtt');
  for (const call of visited) {
    assert.ok(!call.url.includes('SECRET-TOKEN'));
    assert.equal(call.headers['X-Emby-Token'], 'HEADER-TOKEN');
    assert.equal(call.redirect, 'error');
  }
  assert.equal(out, '1\n00:00:01,000 --> 00:00:02,000\nFallback cue\n\n');
});
