const fs = require('node:fs');
const path = require('node:path');
const {execFileSync} = require('node:child_process');

const root = path.resolve(__dirname, '..');
const source = path.join(root, 'extension');
const manifest = JSON.parse(fs.readFileSync(path.join(source, 'manifest.json'), 'utf8'));
const output = path.join(root, 'dist', `emby-media-downloader-${manifest.version}.zip`);

fs.mkdirSync(path.dirname(output), {recursive: true});
fs.rmSync(output, {force: true});
execFileSync('zip', ['-q', '-r', output, '.', '-x', '*.DS_Store'], {cwd: source});
console.log(`Created ${output}`);
