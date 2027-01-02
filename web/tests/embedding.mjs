import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { chromium } from 'playwright';

// Run from the repository root with the debug server and web/dist from this checkout.
const data = await mkdtemp(join(tmpdir(), 'taildrive-web-'));
const server = spawn(process.argv[2] ?? 'target/debug/taildrive-server', {
  env: {
    NO_COLOR: '1',
    TAILDRIVE_BIND: '127.0.0.1:0',
    TAILDRIVE_DATA_DIR: data,
    TAILDRIVE_WEB_DIR: resolve('web/dist'),
    TAILDRIVE_FREE_FLOOR_BYTES: '0',
  },
  stdio: ['ignore', 'pipe', 'inherit'],
});
const closed = once(server, 'close');
const other = createServer();
let browser;
try {
  const lines = createInterface({ input: server.stdout });
  const [line] = await once(lines, 'line', { signal: AbortSignal.timeout(30000) });
  const drive = 'http://' + line.match(/address=(127\.0\.0\.1:\d+)/)[1];
  const file = drive + '/v1/files/content?path=sample.png&inline=1';

  browser = await chromium.launch();
  const page = await browser.newPage({ extraHTTPHeaders: { 'Tailscale-User-Login': 'tester' } });
  page.setDefaultTimeout(10000);
  const png = await page.screenshot({ clip: { x: 0, y: 0, width: 32, height: 16 } });
  await page.goto(drive);
  await page.getByText('This folder is empty').first().waitFor();
  await page.locator('input[type="file"]').setInputFiles({ name: 'sample.png', mimeType: 'image/png', buffer: png });
  const photo = page.locator('.file-name-text[title="sample.png"]');
  await photo.waitFor();
  await page.locator('.media-thumb img').evaluate(img => img.decode());
  await photo.click();
  await page.locator('.viewer-img').evaluate(img => img.decode());
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.locator('.viewer-header').getByRole('button', { name: 'Download' }).click(),
  ]);
  assert.deepEqual(await readFile(await download.path()), png);
  await page.getByRole('button', { name: 'Close viewer' }).click();

  // Check a same-origin frame with an inline image, even in browsers without a PDF viewer.
  await page.evaluate(url => {
    const frame = document.createElement('iframe');
    frame.src = url;
    document.body.append(frame);
  }, file);
  await page.frameLocator('iframe').locator('img').evaluate(img => img.decode());

  const response = await page.request.post(drive + '/v1/shares', {
    data: { path: 'sample.png', expires_in_seconds: 600 },
  });
  assert.equal(response.status(), 201);
  const share = drive + (await response.json()).url;

  // Same host, different port. Compare the same bytes via the two URLs.
  other.on('request', (_, res) => res.writeHead(200, { 'Content-Type': 'text/html' }).end(`
    <img id="shared" src="${share}"><img id="file" src="${file}">
    <iframe src="${drive}/"></iframe><iframe src="${file}"></iframe>
    <a href="${drive}/">Drive</a><a href="${file}">File</a>`));
  other.listen(0, '127.0.0.1');
  await once(other, 'listening');
  const origin = 'http://127.0.0.1:' + other.address().port;
  await page.goto(origin);
  // A blocked frame can retain the requested URL. Check for the app shell and image inside it.
  const frames = page.mainFrame().childFrames().filter(frame => frame.url().startsWith(drive + '/'));
  const contents = await Promise.all(frames.map(frame => frame.locator('#root, img').count()));
  assert.deepEqual({
    shareWidth: await page.locator('#shared').evaluate(img => img.naturalWidth),
    fileWidth: await page.locator('#file').evaluate(img => img.naturalWidth),
    framed: contents.some(Boolean),
  }, { shareWidth: 32, fileWidth: 0, framed: false });

  await page.getByText('File').click();
  await page.waitForURL(file);
  await page.locator('img').evaluate(img => img.decode());
  await page.goBack();
  await page.getByText('Drive').click();
  await photo.waitFor();
  console.log('UI cases passed: 1');
} finally {
  await browser?.close();
  other.close();
  server.kill();
  await closed;
  await rm(data, { recursive: true, force: true });
}
