import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { chromium } from 'playwright';

// An upload must not destroy a file the user was not shown, or a version newer than the one they saw.
// Each case has its own loopback server with the built assets and an in-memory drive. Requests are
// not mocked in the browser, because that drops the ones a page sends while it closes.
async function sendAsset(url, res) {
  const path = url.pathname === '/' ? '/index.html' : url.pathname;
  const mime = { html: 'text/html', css: 'text/css', js: 'text/javascript' }[path.split('.').pop()];
  if (!mime || !(path === '/index.html' || /^\/assets\/[\w.-]+$/.test(path))) return res.writeHead(404).end();
  return res.writeHead(200, { 'Content-Type': mime }).end(await readFile('dist' + path));
}

function send(res, status, json) {
  res.writeHead(status, json ? { 'Content-Type': 'application/json' } : {}).end(json && JSON.stringify(json));
}

function fail(res, status, code, message, details = {}) {
  send(res, status, { error: { code, message, retryable: false, details } });
}

const GiB = 1024 ** 3;
const quota = {
  used_bytes: 0, limit_bytes: 5 * GiB, remaining_bytes: 5 * GiB,
  disk_free_bytes: 20 * GiB, disk_floor_bytes: 5 * GiB, status: 'ok',
};
const sha = (bytes) => createHash('sha256').update(bytes).digest('hex');
const etag = (bytes) => `"${sha(bytes)}"`;
const PART_SIZE = 4 * 1024 * 1024;

/** The mock drive sees only the hash of an upload, so remember how long each test file is. */
const sizes = new Map();

/** Follows precondition.rs: a failed condition returns 409 with the current ETag and keeps the session. */
class Drive {
  files = new Map();
  sessions = new Map();
  /** One entry for each upload that replaced a version: the version it destroyed. */
  replaced = [];
  /** The condition each upload sent: an ETag, 'create' or 'none'. */
  conditions = [];
  created = 0;
  partUploads = 0;
  discarded = 0;
  failParts = false;
  full = false;
  /** While set, single uploads wait for it. */
  stall = null;
  loseResponse = false;
  /** Runs once, just before the next upload commits. */
  beforeCommit = null;
  /** Runs once, after a commit whose response is lost. */
  afterLoss = null;
  holdListing = null;
  /** While set, requests need this Bearer token. */
  token = null;
  /** Requests to end a session that came without the token. */
  refusedDiscards = 0;
  /** While true, no request gets an answer. */
  silent = false;

  put(path, bytes, type = 'file') {
    this.files.set(path, { type, sha256: type === 'file' ? sha(bytes) : null, size: bytes.length });
  }

  item(path) {
    const { type, sha256, size } = this.files.get(path);
    return {
      id: path, name: path, path, type, size_bytes: size, mime: null, sha256, version: 1,
      etag: sha256 && `"${sha256}"`, updated_at: '2026-01-01T00:00:00Z', sync_mode: 'offline',
    };
  }

  async commit({ headers }, res, path, session) {
    const step = this.beforeCommit;
    this.beforeCommit = null;
    await step?.();
    const current = this.files.get(path);
    const currentEtag = current?.sha256 ? `"${current.sha256}"` : null;
    if (this.full) return fail(res, 507, 'ERR_QUOTA_EXCEEDED', 'storage limit reached');
    const ifMatch = headers['if-match'];
    const ifNoneMatch = headers['if-none-match'];
    this.conditions.push(ifMatch ?? (ifNoneMatch === '*' ? 'create' : 'none'));
    if (current?.type === 'folder') return fail(res, 409, 'ERR_CONFLICT', 'path is a folder', { path });
    if ((ifMatch && ifMatch !== currentEtag) || (ifNoneMatch === '*' && current)) {
      return fail(res, 409, 'ERR_CONFLICT', 'precondition failed', { path, current_etag: currentEtag });
    }
    if (current) this.replaced.push(current.sha256);
    const sha256 = headers['x-content-sha256'];
    this.files.set(path, { type: 'file', sha256, size: sizes.get(sha256) });
    if (session) this.sessions.delete(session);
    if (this.loseResponse) {
      this.loseResponse = false;
      this.afterLoss?.();
      return res.destroy();
    }
    return send(res, 201, { item: this.item(path), quota });
  }

  async handle(req, res, url) {
    const { method } = req;
    const body = Buffer.concat(await req.toArray());
    if (this.silent) return;
    if (this.token && req.headers.authorization !== `Bearer ${this.token}`) {
      if (method === 'DELETE') this.refusedDiscards++;
      return fail(res, 401, 'ERR_UNAUTHORIZED', 'authentication required');
    }
    if (url.pathname === '/v1/health') {
      const user = this.token ? null : 'tester';
      return send(res, 200, { status: 'ok', node: 'test', tailnet_user: user, storage_driver: 'local-fs', quota });
    }
    if (url.pathname === '/v1/shares') return send(res, 200, { items: [] });
    if (url.pathname === '/v1/files' && method === 'GET') {
      if (this.holdListing) await this.holdListing;
      return send(res, 200, { path: '', items: [...this.files.keys()].map((path) => this.item(path)), next_cursor: null });
    }
    if (url.pathname === '/v1/files' && method === 'PUT') {
      await this.stall;
      return this.commit(req, res, url.searchParams.get('path'));
    }
    if (url.pathname === '/v1/uploads' && method === 'POST') {
      const id = 'u' + ++this.created;
      this.sessions.set(id, JSON.parse(body).path);
      return send(res, 201, { upload_id: id, part_size: PART_SIZE });
    }
    const [, id, action] = url.pathname.match(/^\/v1\/uploads\/(\w+)(?:\/(\w+))?/) ?? [];
    if (!this.sessions.has(id)) return fail(res, 404, 'ERR_NOT_FOUND', 'not found');
    if (method === 'DELETE') {
      this.discarded++;
      this.sessions.delete(id);
      return send(res, 204);
    }
    if (action === 'parts') {
      if (this.failParts && !url.pathname.endsWith('/1')) return fail(res, 400, 'ERR_BAD_REQUEST', 'part refused');
      this.partUploads++;
      return send(res, 204);
    }
    return this.commit(req, res, this.sessions.get(id), id);
  }
}

const NAME = 'report.bin';
const CHANGED = 'This file changed on TailDrive after you last saw it.';
const EXISTS = 'A file with this name is already on TailDrive.';
const v1 = Buffer.from('version 1');
const other = Buffer.from('from another device');
const newest = Buffer.from('newest from another device');
const mine = Buffer.from('mine');
/** One byte over the single-request limit, so three parts. */
const mineLarge = Buffer.alloc(8 * 1024 * 1024 + 1, 'm');

const holds = (drive, bytes, path = NAME) => assert.equal(drive.files.get(path)?.sha256, sha(bytes));

async function pick(page, bytes, name = NAME) {
  sizes.set(sha(bytes), bytes.length);
  await page.locator('input[type="file"]').setInputFiles([{ name, mimeType: 'application/octet-stream', buffer: bytes }]);
}

const row = (page) => page.locator('.upload-item');
const uploaded = (page) => row(page).locator('.upload-badge', { hasText: 'Uploaded' }).waitFor();
const button = (page, action) => row(page).filter({ hasText: NAME })
  .getByRole('button', { name: `${action} upload of ${NAME}`, exact: true })
  .and(page.getByText(action, { exact: true }));

async function refused(page, message) {
  await row(page).getByText(message).waitFor();
  await button(page, 'Replace').waitFor();
}

async function replace(page) {
  await button(page, 'Replace').click();
  await uploaded(page);
}

async function ended(drive) {
  for (let i = 0; drive.sessions.size && i < 100; i++) await new Promise((resolve) => { setTimeout(resolve, 50); });
  assert.equal(drive.sessions.size, 0, 'the server session is still open');
}

const tokenField = (page) => page.locator('input[type="password"]');

/** Signs in with a token and leaves an upload waiting for Replace, with its session open. */
async function conflictWithToken(page, drive) {
  drive.token = 'secret';
  await page.reload();
  await tokenField(page).fill(drive.token);
  await page.locator('button[type="submit"]').click();
  await page.getByText('This folder is empty').waitFor();
  drive.beforeCommit = () => drive.put(NAME, other);
  await pick(page, mineLarge);
  await refused(page, EXISTS);
  assert.equal(drive.sessions.size, 1);
}

const signOut = (page) => page.getByRole('button', { name: 'Log out' }).click();

/** [name, files on the drive when the page opens, steps] */
const cases = [
  ['single: a file created after the listing stays until the user replaces it', {}, async (page, drive) => {
    drive.put(NAME, other);
    await pick(page, mine);
    await refused(page, EXISTS);
    holds(drive, other);
    // The page now shows the version it refused to overwrite.
    await page.locator(`.file-name-text[title="${NAME}"]`).waitFor();
    await replace(page);
    holds(drive, mine);
    assert.deepEqual(drive.conditions, ['create', etag(other)]);
  }],
  ['single: a version newer than the listing stays until the user replaces it', { [NAME]: v1 }, async (page, drive) => {
    drive.put(NAME, other);
    await pick(page, mine);
    await refused(page, CHANGED);
    holds(drive, other);
    await replace(page);
    holds(drive, mine);
    assert.deepEqual(drive.conditions, [etag(v1), etag(other)]);
  }],
  ['single: the conflict notice leaves the warning and both choices visible on small screens', { [NAME]: v1 }, async (page, drive) => {
    await page.setViewportSize({ width: 390, height: 700 });
    drive.put(NAME, other);
    await pick(page, mine);
    await refused(page, CHANGED);
    await button(page, 'Dismiss').waitFor();
    await page.getByText(`${NAME} was not uploaded. Another version is on TailDrive.`, { exact: true }).waitFor();
    for (const [width, height] of [[390, 700], [320, 480], [640, 320], [768, 600]]) {
      await page.setViewportSize({ width, height });
      const toast = await page.locator('.toast').boundingBox();
      const tray = await page.locator('.upload-tray').boundingBox();
      assert.ok(toast && tray && toast.y >= 0 && tray.y + tray.height <= height);
      assert.ok(toast.y + toast.height <= tray.y || toast.x + toast.width <= tray.x,
        `notification covers the upload tray at ${width}px`);
    }
    holds(drive, other);
  }],
  ['single: the version on screen is replaced directly', { [NAME]: v1 }, async (page, drive) => {
    await pick(page, mine);
    await uploaded(page);
    holds(drive, mine);
    assert.deepEqual(drive.conditions, [etag(v1)]);
  }],
  ['single: Replace covers only the version that was reported', {}, async (page, drive) => {
    drive.put(NAME, other);
    await pick(page, mine);
    await refused(page, EXISTS);
    drive.put(NAME, newest);
    await button(page, 'Replace').click();
    await refused(page, CHANGED);
    holds(drive, newest);
    await replace(page);
    assert.deepEqual(drive.replaced, [sha(newest)]);
  }],
  ['single: a file hidden by the search was not shown', { [NAME]: v1 }, async (page, drive) => {
    await page.getByPlaceholder('Filter files…').fill('zzz');
    await page.locator('.file-name-text').waitFor({ state: 'detached' });
    await pick(page, mine);
    await refused(page, EXISTS);
    holds(drive, v1);
  }],
  ['single: a file deleted after the listing is created again', { [NAME]: v1 }, async (page, drive) => {
    drive.files.delete(NAME);
    await pick(page, mine);
    await uploaded(page);
    assert.deepEqual(drive.conditions, [etag(v1), 'create']);
  }],
  ['single: a folder at the path is an ordinary failure', {}, async (page, drive) => {
    drive.put(NAME, '', 'folder');
    await pick(page, mine);
    await row(page).getByText('path is a folder').waitFor();
    await button(page, 'Retry').waitFor();
    assert.equal(drive.files.get(NAME).type, 'folder');
    assert.deepEqual(drive.conditions, ['create']);
  }],
  ['single: a decomposed name matches the file on screen', { ['caf\u00e9.bin']: v1 }, async (page, drive) => {
    await pick(page, mine, 'cafe\u0301.bin');
    await uploaded(page);
    holds(drive, mine, 'caf\u00e9.bin');
    assert.deepEqual(drive.conditions, [etag(v1)]);
  }],
  ['single: a retry after a lost response finds its own commit', { [NAME]: v1 }, async (page, drive) => {
    drive.loseResponse = true;
    await pick(page, mine);
    await uploaded(page);
    holds(drive, mine);
    assert.deepEqual(drive.replaced, [sha(v1)]);
    assert.deepEqual(drive.conditions, [etag(v1), etag(v1)]);
  }],
  ['single: a retry after a lost response keeps a newer version', {}, async (page, drive) => {
    drive.loseResponse = true;
    drive.afterLoss = () => drive.put(NAME, other);
    await pick(page, mine);
    await refused(page, EXISTS);
    holds(drive, other);
    assert.deepEqual(drive.replaced, []);
  }],
  ['multipart: a file created during the upload stays, and Replace sends no part again', {}, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, EXISTS);
    holds(drive, other);
    assert.equal(drive.partUploads, 3);
    await replace(page);
    holds(drive, mineLarge);
    assert.equal(drive.partUploads, 3);
    assert.deepEqual(drive.conditions, ['create', etag(other)]);
  }],
  ['multipart: a version newer than the listing stays, and Dismiss frees the parts', { [NAME]: v1 }, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, CHANGED);
    await button(page, 'Dismiss').click();
    await row(page).waitFor({ state: 'detached' });
    holds(drive, other);
    assert.equal(drive.discarded, 1);
  }],
  ['multipart: a resumed upload keeps the version it was started against', { [NAME]: v1 }, async (page, drive) => {
    drive.failParts = true;
    await pick(page, mineLarge);
    await row(page).getByText('part refused').waitFor();
    drive.failParts = false;
    drive.put(NAME, other);
    // The page shows the newer version before the user resumes. They did not choose to replace it.
    await page.getByRole('button', { name: 'Shared Links' }).click();
    await page.getByRole('button', { name: 'My Drive' }).click();
    await page.locator('.file-row', { hasText: `${other.length} B` }).waitFor();
    await button(page, 'Retry').click();
    await refused(page, CHANGED);
    holds(drive, other);
    assert.equal(drive.created, 1);
    await replace(page);
    holds(drive, mineLarge);
  }],
  ['multipart: a retry after a lost response finds its own commit', { [NAME]: v1 }, async (page, drive) => {
    drive.loseResponse = true;
    await pick(page, mineLarge);
    await uploaded(page);
    holds(drive, mineLarge);
    assert.deepEqual(drive.replaced, [sha(v1)]);
    assert.equal(drive.partUploads, 3);
  }],
  ['multipart: a retry after a lost response keeps a newer version', {}, async (page, drive) => {
    drive.loseResponse = true;
    drive.afterLoss = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, EXISTS);
    holds(drive, other);
    assert.deepEqual(drive.replaced, []);
  }],
  ['multipart: Replace uploads again when the server ended the session', {}, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, EXISTS);
    drive.sessions.clear();
    await replace(page);
    holds(drive, mineLarge);
    assert.deepEqual(drive.replaced, [sha(other)]);
    assert.equal(drive.partUploads, 6);
  }],
  ['multipart: reloading after a conflict ends the session', {}, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, EXISTS);
    await page.reload();
    await ended(drive);
    holds(drive, other);
  }],
  ['multipart: closing the tab after a quota failure ends the session', {}, async (page, drive) => {
    drive.full = true;
    await pick(page, mineLarge);
    await row(page).getByText('storage limit reached').waitFor();
    assert.equal(drive.sessions.size, 1);
    await page.goto('about:blank');
    await ended(drive);
  }],
  ['multipart: signing out after a conflict ends the session', {}, async (page, drive) => {
    await conflictWithToken(page, drive);
    await signOut(page);
    await tokenField(page).waitFor();
    await ended(drive);
    assert.equal(drive.discarded, 1);
    assert.equal(drive.refusedDiscards, 0);
    holds(drive, other);
  }],
  ['multipart: signing out does not wait for a server that never answers', {}, async (page, drive) => {
    await conflictWithToken(page, drive);
    drive.silent = true;
    await signOut(page);
    await page.locator('.app-shell').waitFor({ state: 'detached', timeout: 1000 });
    assert.equal(await page.evaluate(() => Object.values(localStorage).includes('secret')), false);
  }],
  ['multipart: leaving while the upload completes does not end it', {}, async (page, drive) => {
    let release;
    const left = new Promise((resolve) => { release = resolve; });
    let completing;
    const started = new Promise((resolve) => { completing = resolve; });
    drive.beforeCommit = async () => { completing(); await left; };
    await pick(page, mineLarge);
    await started;
    await page.goto('about:blank');
    release();
    await page.waitForTimeout(300);
    assert.equal(drive.discarded, 0);
  }],
  ['multipart: cancelling a queued Replace ends the session', {}, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, other);
    await pick(page, mineLarge);
    await refused(page, EXISTS);
    let release;
    drive.stall = new Promise((resolve) => { release = resolve; });
    await page.locator('input[type="file"]').setInputFiles([1, 2, 3, 4].map((n) => (
      { name: `slot${n}.txt`, mimeType: 'text/plain', buffer: Buffer.from(`slot ${n}`) })));
    await page.locator('.upload-badge', { hasText: 'Uploading' }).nth(3).waitFor();
    const queued = page.locator('.upload-item', { hasText: NAME });
    await button(page, 'Replace').click();
    await queued.getByText('Queued').waitFor();
    await button(page, 'Cancel').click();
    await queued.waitFor({ state: 'detached' });
    await ended(drive);
    holds(drive, other);
    release();
    await page.locator('.upload-badge', { hasText: 'Uploaded' }).nth(3).waitFor();
  }],
  ['multipart: the same bytes from another device finish the upload', {}, async (page, drive) => {
    drive.beforeCommit = () => drive.put(NAME, mineLarge);
    await pick(page, mineLarge);
    await uploaded(page);
    assert.deepEqual(drive.replaced, []);
    assert.equal(drive.sessions.size, 0);
  }],
];

let browser;

async function open(files, holdListing) {
  const drive = new Drive();
  for (const [path, bytes] of Object.entries(files)) drive.put(path, bytes);
  drive.holdListing = holdListing;
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, serviceWorkers: 'block' });
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  const errors = [];
  page.on('pageerror', (error) => errors.push(error.message));
  const server = createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const done = url.pathname.startsWith('/v1/') ? drive.handle(req, res, url) : sendAsset(url, res);
    done.catch((error) => { if (!req.destroyed) errors.push(error.message); res.destroy(); });
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  const close = async () => {
    await context.close();
    server.close();
    server.closeAllConnections();
  };
  return { page, drive, errors, close };
}

async function run([name, files, steps]) {
  const { page, drive, errors, close } = await open(files);
  try {
    const count = Object.keys(files).length;
    await (count ? page.locator('.file-name-text') : page.getByText('This folder is empty')).first().waitFor();
    await steps(page, drive);
    assert.deepEqual(errors, []);
  } catch (error) {
    throw new Error(`${name}\n${error.message}`);
  } finally {
    await close();
  }
}

async function runBeforeListing() {
  let release;
  const { page, drive, close } = await open({ [NAME]: v1 }, new Promise((resolve) => { release = resolve; }));
  try {
    await page.getByRole('button', { name: 'Upload' }).first().waitFor();
    await pick(page, mine);
    await refused(page, EXISTS);
    holds(drive, v1);
  } catch (error) {
    throw new Error(`single: a listing that has not loaded shows nothing\n${error.message}`);
  } finally {
    release();
    await close();
  }
}

try {
  browser = await chromium.launch();
  const results = await Promise.allSettled([...cases.map(run), runBeforeListing()]);
  const failures = results.filter(({ status }) => status === 'rejected');
  for (const { reason } of failures) console.error('FAILED ' + reason.message + '\n');
  console.log('UI cases passed: ' + (results.length - failures.length));
  if (failures.length) process.exitCode = 1;
} finally {
  await browser?.close();
}
