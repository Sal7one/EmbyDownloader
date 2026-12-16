const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {webcrypto} = require('node:crypto');

const sourceCode = fs.readFileSync(path.join(__dirname, '../extension/emby.js'), 'utf8');

async function snapshot({
  item = {Id: '42', Name: 'Sample Film', MediaType: 'Video', ServerId: 'server'},
  source = {Id: 'version-4k', Container: 'mkv', Size: 9000},
  local = true,
  missingLoader = false,
  failedLoader = false,
  callbackLoader = false,
  details = null,
} = {}) {
  const player = {isLocalPlayer: local};
  const api = {
    accessToken: () => 'test-token',
    serverAddress: () => 'https://media.test',
    serverId: () => 'server',
    getUrl: (endpoint, options = {}) => {
      const url = new URL(endpoint, 'https://media.test/emby/');
      for (const [key, value] of Object.entries(options)) if (value !== undefined) url.searchParams.set(key, value);
      return url.href;
    },
  };
  const modules = [
    {default: {getCurrentPlayer: () => player, currentItem: () => item, currentMediaSource: () => source}},
    {default: {getApiClient: () => api}},
  ];
  const views = details ? [{
    closest: () => details.hidden ? {} : null,
    getClientRects: () => details.hidden ? [] : [{}],
    querySelector: () => ({value: details.selectedId || ''}),
    controller: {
      currentItem: details.item,
      _currentPlaybackMediaSources: details.sources,
      paused: details.paused,
      getApiClient: () => api,
    },
  }] : [];
  const context = vm.createContext({
    setTimeout, clearTimeout, crypto: webcrypto, URL, Intl,
    document: {documentElement: {hasAttribute: () => true}, querySelectorAll: () => views},
    window: {
      require: missingLoader ? undefined : (_, callback) => {
        if (failedLoader) return Promise.reject(new Error('secret-token-dont-display'));
        if (callbackLoader) { callback(...modules); return; }
        return Promise.resolve(modules);
      },
    },
  });
  vm.runInContext(sourceCode, context);
  return context.readEmbyPlayback();
}

test('reads playback, extracts >12 text subtitles and PGS picture count, and strips DeliveryUrl tokens', async () => {
  const streams = [
    {Type: 'Subtitle', Index: 0, Codec: 'pgssub', Language: 'eng', IsTextSubtitleStream: false},
    ...Array.from({length: 16}, (_, idx) => ({
      Type: 'Subtitle',
      Index: idx + 1,
      Codec: 'subrip',
      Language: idx === 15 ? 'ar' : 'en',
      Title: `Track ${idx + 1}`,
      IsTextSubtitleStream: true,
      IsExternal: idx === 15,
      DeliveryUrl: idx === 15 ? '/Videos/42/version-4k/Subtitles/16/0/Stream.srt?api_key=LEAK' : undefined,
    })),
  ];
  const result = await snapshot({source: {Id: 'version-4k', Container: 'mkv', Size: 9000, MediaStreams: streams}});
  assert.equal(result.status, 'ready');
  assert.equal(result.subtitles.length, 16);
  assert.equal(result.pictureSubtitleCount, 1);
  assert.equal(result.subtitles[15].deliveryUrl, '/Videos/42/version-4k/Subtitles/16/0/Stream.srt');
  assert.ok(!result.subtitles[15].deliveryUrl.includes('LEAK'));
});

test('supports details page downloads and honors version selector', async () => {
  const detailMovie = {Id: '88', Name: 'Before Play', MediaType: 'Video', Type: 'Movie', ServerId: 'server'};
  const detailSources = [{Id: 'original', Container: 'mkv', Size: 100}, {Id: 'hd', Container: 'mp4', Size: 50}];
  const result = await snapshot({item: null, details: {item: detailMovie, sources: detailSources, selectedId: 'hd'}});
  assert.equal(result.status, 'ready');
  assert.equal(result.context, 'details');
  assert.equal(result.mediaSourceId, 'hd');
  assert.equal(result.container, 'mp4');
});

test('marks Season and Series details as batchEligible while keeping Firefox direct download idle', async () => {
  const season = {Id: 's1', Name: 'Season 1', Type: 'Season', IsFolder: true, ServerId: 'server'};
  const result = await snapshot({item: null, details: {item: season, sources: []}});
  assert.equal(result.status, 'idle');
  assert.equal(result.batchEligible, true);
  assert.equal(result.itemId, 's1');
});

test('formats episode titles with series, season, and episode code', async () => {
  const result = await snapshot({
    item: {Id: '42', Type: 'Episode', MediaType: 'Video', Name: 'Pilot', SeriesName: 'Demo Show', ParentIndexNumber: 1, IndexNumber: 2},
  });
  assert.equal(result.title, 'Demo Show - S01E02 - Pilot');
});

test('rejects live TV, remote players, and never leaks loader error strings', async () => {
  assert.equal((await snapshot({source: {IsInfiniteStream: true}})).status, 'unsupported');
  assert.equal((await snapshot({local: false})).status, 'unsupported');
  const failed = await snapshot({failedLoader: true});
  assert.equal(failed.status, 'unavailable');
  assert.ok(!JSON.stringify(failed).includes('secret-token'));
});
