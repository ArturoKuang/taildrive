import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { chromium } from 'playwright';

const server = createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  const path = url.pathname === '/' ? '/index.html' : url.pathname;
  const mime = { html: 'text/html', css: 'text/css', js: 'text/javascript' }[path.split('.').pop()];
  if (!mime || !(path === '/index.html' || /^\/assets\/[\w.-]+$/.test(path))) {
    res.writeHead(404).end();
    return;
  }
  try {
    const bytes = await readFile('dist' + path);
    res.writeHead(200, { 'Content-Type': mime }).end(bytes);
  } catch {
    res.writeHead(404).end();
  }
});

const BASE_HEALTH = {
  status: 'ok',
  node: 'test-node',
  tailnet_user: 'tester@example.test',
  storage_driver: 'local-fs',
  quota: {
    used_bytes: 1024,
    limit_bytes: 5 * 1024 * 1024 * 1024,
    remaining_bytes: 5 * 1024 * 1024 * 1024 - 1024,
    disk_free_bytes: 20 * 1024 * 1024 * 1024,
    disk_floor_bytes: 5 * 1024 * 1024 * 1024,
    status: 'ok',
  },
};

function makeItem(overrides) {
  return {
    id: overrides.id ?? 'f_1',
    name: overrides.name ?? 'file.txt',
    path: overrides.path ?? overrides.name ?? 'file.txt',
    type: overrides.type ?? 'file',
    size_bytes: overrides.size_bytes ?? 12,
    mime: overrides.mime === undefined ? 'text/plain' : overrides.mime,
    sha256: overrides.sha256 === undefined ? 'a'.repeat(64) : overrides.sha256,
    version: overrides.version ?? 1,
    etag: overrides.etag === undefined ? `"${'a'.repeat(64)}"` : overrides.etag,
    updated_at: overrides.updated_at ?? '2026-12-30T00:00:00Z',
    sync_mode: overrides.sync_mode ?? 'offline',
    sync_mode_inherited: overrides.sync_mode_inherited ?? true,
    ...(overrides.folder_bytes !== undefined ? { folder_bytes: overrides.folder_bytes } : {}),
    ...(overrides.folder_file_count !== undefined ? { folder_file_count: overrides.folder_file_count } : {}),
  };
}

async function newMockPage(browser, origin, handler, opts = {}) {
  const context = await browser.newContext({
    viewport: opts.viewport ?? { width: 1280, height: 800 },
    serviceWorkers: 'block',
    acceptDownloads: true,
  });
  const page = await context.newPage();
  page.setDefaultTimeout(5000);
  const pageErrors = [];
  page.on('pageerror', (err) => pageErrors.push(err.message));
  await page.route('**/*', async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.origin === origin && (url.pathname === '/' || url.pathname.startsWith('/assets/'))) {
      return route.continue();
    }
    const handled = await handler(route, req, url);
    if (!handled) {
      return route.fulfill({
        status: 404,
        contentType: 'application/json',
        body: JSON.stringify({ error: { code: 'ERR_NOT_FOUND', message: 'unhandled ' + url.pathname, retryable: false, details: {} } }),
      });
    }
  });
  return { context, page, pageErrors };
}

async function openFileList({ failRefresh = false } = {}) {
  const items = ['a.txt', 'b.pdf', 'c.pdf', 'd.txt'].map((name) => makeItem({ id: name, name }));
  let loaded = false;
  const mock = await newMockPage(browser, origin, async (route, req, url) => {
    if (url.pathname === '/v1/health') {
      await route.fulfill({ json: BASE_HEALTH });
    } else if (url.pathname === '/v1/shares') {
      await route.fulfill({ json: { items: [] } });
    } else if (url.pathname === '/v1/files' && req.method() === 'GET') {
      if (loaded && failRefresh) {
        await route.fulfill({
          status: 503,
          json: { error: { code: 'unavailable', message: 'Refresh unavailable', retryable: true, details: {} } },
        });
      } else {
        await route.fulfill({ json: { path: '', items, next_cursor: null } });
        loaded = true;
      }
    } else if (url.pathname === '/v1/files/content') {
      await route.fulfill({ body: 'sample bytes' });
    } else {
      return false;
    }
    return true;
  });
  await mock.page.goto(origin + '/');
  await mock.page.getByRole('checkbox', { name: 'Select a.txt' }).waitFor();
  return mock;
}

server.listen(0, '127.0.0.1');
await once(server, 'listening');
const origin = 'http://127.0.0.1:' + server.address().port;

let browser;
let passed = 0;

try {
  browser = await chromium.launch();

  // Shift-click works on both the input and the enlarged area around it.
  for (const target of ['input', 'label']) {
    const { context, page, pageErrors } = await openFileList();
    const rows = page.locator('.file-row');
    if (target === 'label') {
      const position = { x: 2, y: 2 };
      await rows.first().locator('.file-check-target').click({ position });
      await rows.last().locator('.file-check-target').click({ position, modifiers: ['Shift'] });
    } else {
      await rows.first().getByRole('checkbox').click();
      // Moving focus changes the highlighted row without moving the checkbox anchor.
      await rows.nth(1).locator('[data-file-row]').focus();
      await rows.last().getByRole('checkbox').click({ modifiers: ['Shift'] });
    }
    assert.equal(await rows.locator('input:checked').count(), 4, `Shift-click on ${target} must include the intervening rows`);
    assert.equal(await page.evaluate(() => window.getSelection().toString()), '');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // An unchecked row must not anchor a range, even when another file stays checked.
  {
    const { context, page, pageErrors } = await openFileList();
    const check = (name) => page.getByRole('checkbox', { name: 'Select ' + name });
    await check('a.txt').click();
    await check('c.pdf').click();
    await check('c.pdf').click();
    await check('d.txt').click({ modifiers: ['Shift'] });
    assert.deepEqual(await page.locator('.file-row:has(input:checked) .file-name-text').allTextContents(), ['a.txt', 'd.txt']);
    await check('b.pdf').click({ modifiers: ['Shift'] });
    assert.equal(await page.locator('.file-row input:checked').count(), 4, 'd.txt starts the next range');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Every way to end a selection must forget the previous Shift-click anchor.
  for (const action of ['Clear', 'Download 1 selected', 'Uncheck', 'Uncheck all']) {
    const { context, page, pageErrors } = await openFileList();
    const first = page.getByRole('checkbox', { name: 'Select a.txt' });
    await first.click();
    if (action === 'Uncheck') {
      await first.click();
    } else if (action === 'Uncheck all') {
      const header = page.getByRole('checkbox', { name: 'Select all items in this folder' });
      await header.click();
      await header.click();
    } else {
      await page.getByRole('button', { name: action, exact: true }).click();
    }
    assert.equal(await page.locator('.file-row input:checked').count(), 0);
    await page.getByRole('checkbox', { name: 'Select d.txt' }).click({ modifiers: ['Shift'] });
    assert.deepEqual(await page.locator('.file-row:has(input:checked) .file-name-text').allTextContents(), ['d.txt'], action);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Row and tile menus share keyboard navigation and the same delete confirmation.
  for (const view of ['list', 'grid']) {
    const { context, page, pageErrors } = await openFileList();
    const deletes = [];
    page.on('request', (req) => { if (req.method() === 'DELETE') deletes.push(req.url()); });
    if (view === 'grid') await page.getByRole('button', { name: 'Grid gallery view' }).click();
    const trigger = page.getByRole('button', { name: 'More actions for b.pdf' });
    const menu = page.getByRole('menu', { name: 'Actions for b.pdf' });
    const focused = (locator) => locator.evaluate((el) => document.activeElement === el);
    const item = (name) => menu.getByRole('menuitem', { name, exact: true });
    await trigger.press('Enter');
    await menu.waitFor();
    assert.equal(await trigger.getAttribute('aria-expanded'), 'true');
    assert.ok(await focused(item('Preview')), 'Enter moves focus into the menu');
    await page.keyboard.press('ArrowDown');
    assert.ok(await focused(item('Download')));
    await page.keyboard.press('ArrowUp');
    assert.ok(await focused(item('Preview')));
    await page.keyboard.press('Escape');
    await menu.waitFor({ state: 'hidden' });
    assert.equal(await trigger.getAttribute('aria-expanded'), 'false');
    assert.ok(await focused(trigger));
    await page.keyboard.press('Space');
    await menu.waitFor();
    // A workspace shortcut that moves focus must also release the menu's Tab handler.
    await page.keyboard.press('Control+k');
    assert.ok(await focused(page.getByRole('textbox', { name: 'Search current folder' })));
    assert.equal(await menu.isVisible(), false);
    await trigger.press('Enter');
    await menu.waitFor();
    await page.keyboard.press('ArrowUp');
    assert.ok(await focused(item('Delete')));
    await page.keyboard.press('Enter');
    const dialog = page.getByRole('dialog', { name: 'Delete file?' });
    await dialog.waitFor();
    assert.match(await dialog.innerText(), /b\.pdf will be permanently deleted/);
    await dialog.getByRole('button', { name: 'Cancel' }).press('Enter');
    await dialog.waitFor({ state: 'hidden' });
    assert.deepEqual(deletes, []);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Only matching rows participate in select-all. Download includes the hidden selection.
  {
    const { context, page, pageErrors } = await openFileList();
    await page.getByRole('checkbox', { name: 'Select a.txt' }).click();
    const search = page.getByRole('textbox', { name: 'Search current folder' });
    await search.fill('.pdf');
    const summary = page.locator('.folder-count');
    assert.match(await summary.innerText(), /1 selected.*1 hidden/);
    const header = page.getByRole('checkbox', { name: 'Select all matching items' });
    assert.equal(await header.isChecked(), false);
    await header.click();
    assert.match(await summary.innerText(), /3 selected.*1 hidden/);
    assert.equal(await header.isChecked(), true);
    await header.click();
    assert.equal(await page.locator('.file-row input:checked').count(), 0);
    assert.match(await summary.innerText(), /1 selected.*1 hidden/);
    await page.getByRole('button', { name: 'Select all matching items' }).click();
    await search.fill('');
    assert.deepEqual(await page.locator('.file-row:has(input:checked) .file-name-text').allTextContents(), ['a.txt', 'b.pdf', 'c.pdf']);
    await search.fill('.pdf');
    const requests = ['a.txt', 'b.pdf', 'c.pdf'].map((name) =>
      page.waitForRequest((req) => req.url().endsWith('/v1/files/content?path=' + name)));
    await page.getByRole('button', { name: 'Download 3 selected' }).click();
    await Promise.all(requests);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // A failed refresh leaves a searchable cached listing, even with zero matches.
  {
    const { context, page, pageErrors } = await openFileList({ failRefresh: true });
    await page.getByRole('button', { name: 'Shared Links' }).click();
    await page.getByRole('button', { name: 'My Drive' }).click();
    const banner = page.locator('.refresh-error');
    await banner.waitFor();
    await page.getByRole('textbox', { name: 'Search current folder' }).fill('missing');
    assert.equal(await banner.isVisible(), true);
    assert.equal(await banner.getByRole('button', { name: 'Retry' }).isVisible(), true);
    assert.match(await page.locator('.folder-count').innerText(), /^0 of 4/);
    assert.equal(await page.locator('.empty-state h3').innerText(), 'No matching files');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #46: Toggling current folder sync mode from toolbar chip keeps folder populated and refreshes children.
  {
    let folderMode = 'online_only';
    let photosListCalls = 0;
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        const p = url.searchParams.get('path') || '';
        if (p === '') {
          await route.fulfill({
            json: {
              path: '',
              items: [makeItem({ id: 'd_1', name: 'photos', path: 'photos', type: 'folder', size_bytes: 0, mime: null, sha256: null, etag: null, sync_mode: folderMode, sync_mode_inherited: false })],
              next_cursor: null,
            },
          });
          return true;
        }
        if (p === 'photos') {
          photosListCalls++;
          await route.fulfill({
            json: {
              path: 'photos',
              items: [makeItem({ id: 'f_1', name: 'hello.txt', path: 'photos/hello.txt', sync_mode: folderMode, sync_mode_inherited: true })],
              next_cursor: null,
            },
          });
          return true;
        }
      }
      if (url.pathname === '/v1/files/sync-mode' && req.method() === 'PUT') {
        const body = req.postDataJSON();
        folderMode = body.sync_mode;
        await route.fulfill({
          json: {
            item: makeItem({ id: 'd_1', name: 'photos', path: 'photos', type: 'folder', size_bytes: 0, mime: null, sha256: null, etag: null, sync_mode: folderMode, sync_mode_inherited: true }),
            affected_count: 2,
          },
        });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("photos")').click();
    await page.locator('.file-name-text:has-text("hello.txt")').waitFor();
    const callsBefore = photosListCalls;
    await page.locator('.folder-sync-chip').click();
    await page.locator('.toast:has-text("Available offline")').waitFor();
    assert.equal(await page.locator('text=Folder unavailable offline').isVisible(), false, 'must not show offline empty state');
    assert.equal(await page.locator('.file-name-text:has-text("hello.txt")').isVisible(), true, 'folder contents must remain visible');
    await page.waitForTimeout(100);
    assert.ok(photosListCalls > callsBefore, 'must refresh current folder to update inherited sync_mode');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #48: Multipart upload cancel during init uploads zero parts, and queued cancel aborts server checkpoint.
  {
    let initResolve;
    let initCalls = 0;
    let partPutsForInitCancel = 0;
    const abortedIds = [];
    const stallPutResolvers = [];
    let failSecondUploadPart2 = false;

    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({ json: { path: '', items: [], next_cursor: null } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'PUT') {
        await new Promise((r) => stallPutResolvers.push(r));
        await route.fulfill({ status: 201, json: { item: makeItem({ name: 's.txt', path: 's.txt', size_bytes: 1 }), quota: BASE_HEALTH.quota } }).catch(() => {});
        return true;
      }
      if (url.pathname === '/v1/uploads' && req.method() === 'POST') {
        initCalls++;
        const id = `u_${initCalls}`;
        if (initCalls === 1) {
          await new Promise((r) => { initResolve = r; });
        }
        await route.fulfill({ status: 201, json: { upload_id: id, part_size: 4 * 1024 * 1024 } });
        return true;
      }
      const partMatch = url.pathname.match(/^\/v1\/uploads\/([^/]+)\/parts\/(\d+)$/);
      if (partMatch && req.method() === 'PUT') {
        if (partMatch[1] === 'u_1') {
          partPutsForInitCancel++;
          await route.fulfill({ status: 204 });
          return true;
        }
        if (partMatch[1] === 'u_2' && failSecondUploadPart2 && partMatch[2] !== '1') {
          await route.fulfill({ status: 400, json: { error: { code: 'ERR_BAD', message: 'boom', retryable: false, details: {} } } });
          return true;
        }
        await route.fulfill({ status: 204 });
        return true;
      }
      const delMatch = url.pathname.match(/^\/v1\/uploads\/([^/]+)$/);
      if (delMatch && req.method() === 'DELETE') {
        abortedIds.push(delMatch[1]);
        await route.fulfill({ status: 204 });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('text=This folder is empty').waitFor();
    const inputEl = page.locator('input[type="file"]');
    const big9Mb = Buffer.alloc(9 * 1024 * 1024, 0x41);

    // Part A: cancel while POST /v1/uploads is in flight
    await inputEl.setInputFiles([{ name: 'cancel-init.bin', mimeType: 'application/octet-stream', buffer: big9Mb }]);
    await page.locator('.upload-item:has-text("cancel-init.bin") button:has-text("Cancel")').click();
    initResolve();
    await page.waitForTimeout(300);
    assert.equal(partPutsForInitCancel, 0, 'cancelled multipart upload must not upload any parts');
    assert.ok(abortedIds.includes('u_1'), 'cancelled multipart upload must abort server upload u_1');

    // Part B: cancel a queued retry that holds server checkpoint u_2
    failSecondUploadPart2 = true;
    await inputEl.setInputFiles([{ name: 'queued-ckpt.bin', mimeType: 'application/octet-stream', buffer: big9Mb }]);
    await page.locator('.upload-item:has-text("queued-ckpt.bin") .upload-badge:has-text("Failed")').waitFor();
    await inputEl.setInputFiles([
      { name: 's1.txt', mimeType: 'text/plain', buffer: Buffer.from('1') },
      { name: 's2.txt', mimeType: 'text/plain', buffer: Buffer.from('2') },
      { name: 's3.txt', mimeType: 'text/plain', buffer: Buffer.from('3') },
      { name: 's4.txt', mimeType: 'text/plain', buffer: Buffer.from('4') },
    ]);
    await page.waitForTimeout(150);
    await page.locator('.upload-item:has-text("queued-ckpt.bin") button:has-text("Retry")').click();
    await page.locator('.upload-item:has-text("queued-ckpt.bin") .upload-badge:has-text("Queued")').waitFor();
    await page.locator('.upload-item:has-text("queued-ckpt.bin") button:has-text("Cancel")').click();
    await page.waitForTimeout(200);
    for (const r of stallPutResolvers) r();
    assert.ok(abortedIds.includes('u_2'), 'cancelling queued retry must abort server upload u_2');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // A failed discard keeps the upload as failed, never completes it, and frees its slot for waiting uploads.
  {
    let inits = 0;
    let completes = 0;
    let discardsFail = true;
    let smallPuts = 0;
    const heldDiscards = [];
    const discarded = [];
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      const method = req.method();
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
      } else if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
      } else if (url.pathname === '/v1/files' && method === 'GET') {
        await route.fulfill({ json: { path: '', items: [], next_cursor: null } });
      } else if (url.pathname === '/v1/files' && method === 'PUT') {
        smallPuts++;
        await route.fulfill({ status: 201, json: { item: makeItem({ name: 'small.txt' }), quota: BASE_HEALTH.quota } });
      } else if (url.pathname === '/v1/uploads') {
        await route.fulfill({ status: 201, json: { upload_id: `u_${++inits}`, part_size: 4 * 1024 * 1024 } });
      } else if (url.pathname.endsWith('/complete')) {
        completes++;
        return false;
      } else if (/\/parts\/\d+$/.test(url.pathname)) {
        await route.fulfill({ status: 400, json: { error: { code: 'ERR_BAD', message: 'boom', retryable: false, details: {} } } });
      } else if (url.pathname.startsWith('/v1/uploads/') && method === 'DELETE') {
        if (discardsFail) {
          await new Promise((resolve) => heldDiscards.push(resolve));
          await route.fulfill({ status: 503, json: { error: { code: 'ERR_BUSY', message: 'busy', retryable: true, details: {} } } });
        } else {
          discarded.push(url.pathname.split('/').pop());
          await route.fulfill({ status: 204 });
        }
      } else {
        return false;
      }
      return true;
    });

    await page.goto(origin + '/');
    await page.locator('text=This folder is empty').waitFor();
    const buffer = Buffer.alloc(9 * 1024 * 1024, 0x41);
    const row = (name) => page.locator(`.upload-item:has-text("${name}")`);
    const names = ['big1.bin', 'big2.bin', 'big3.bin', 'big4.bin'];
    for (const name of names) {
      await page.locator('input[type="file"]').setInputFiles([{ name, mimeType: 'application/octet-stream', buffer }]);
      await row(name).locator('.upload-badge:has-text("Failed")').waitFor();
    }
    for (const name of names) await row(name).getByRole('button', { name: 'Dismiss' }).click();
    while (heldDiscards.length < names.length) await page.waitForTimeout(20);
    await page.locator('input[type="file"]').setInputFiles([{ name: 'small.txt', mimeType: 'text/plain', buffer: Buffer.from('x') }]);
    await row('small.txt').locator('.upload-badge:has-text("Queued")').waitFor();
    for (const release of heldDiscards) release();
    await row('small.txt').locator('.upload-badge:has-text("Uploaded")').waitFor();
    assert.equal(smallPuts, 1);
    for (const name of names) await row(name).locator('.upload-badge:has-text("Failed")').waitFor();
    discardsFail = false;
    await row('big1.bin').getByRole('button', { name: 'Dismiss' }).click();
    await row('big1.bin').waitFor({ state: 'detached' });
    assert.deepEqual(discarded, ['u_1'], 'dismissing one upload must discard only its own session');
    assert.equal(completes, 0, 'a dismissed upload must not complete');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #45: Overwriting an image busts immutable thumbnail browser cache via content version param.
  {
    const sha1 = '1'.repeat(64);
    const sha2 = '2'.repeat(64);
    let currentSha = sha1;
    let currentVersion = 1;
    const thumbVersionsSeen = [];

    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [makeItem({
              id: 'f_img',
              name: 'pic.png',
              path: 'pic.png',
              size_bytes: 100,
              mime: 'image/png',
              sha256: currentSha,
              version: currentVersion,
              etag: `"${currentSha}"`,
            })],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'PUT') {
        currentSha = sha2;
        currentVersion = 2;
        await route.fulfill({
          status: 200,
          json: {
            item: makeItem({
              id: 'f_img',
              name: 'pic.png',
              path: 'pic.png',
              size_bytes: 100,
              mime: 'image/png',
              sha256: currentSha,
              version: currentVersion,
              etag: `"${currentSha}"`,
            }),
            quota: BASE_HEALTH.quota,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/thumbnail') {
        thumbVersionsSeen.push(url.searchParams.get('v'));
        const fill = currentSha === sha1 ? '#ff0000' : '#0000ff';
        await route.fulfill({
          status: 200,
          headers: {
            'Content-Type': 'image/svg+xml',
            'Cache-Control': 'public, max-age=31536000, immutable',
          },
          body: `<svg xmlns="http://www.w3.org/2000/svg" width="4" height="4"><rect width="4" height="4" fill="${fill}"/></svg>`,
        });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('.file-row .media-thumb img').waitFor();
    await page.waitForFunction(() => {
      const img = document.querySelector('.file-row .media-thumb img');
      return Boolean(img && img.complete && img.naturalWidth > 0);
    });
    const src1 = await page.locator('.file-row .media-thumb img').getAttribute('src');
    await page.locator('input[type="file"]').setInputFiles([{ name: 'pic.png', mimeType: 'image/png', buffer: Buffer.from('v2-bytes') }]);
    await page.locator('.upload-item:has-text("pic.png") .upload-badge:has-text("Uploaded")').waitFor();
    await page.waitForTimeout(200);
    const src2 = await page.locator('.file-row .media-thumb img').getAttribute('src');
    assert.notEqual(src1, src2, 'thumbnail URL must change after overwrite');
    assert.ok(src2?.includes(`v=${sha2}`), `expected thumbnail URL to include v=${sha2}, got ${src2}`);
    assert.deepEqual(thumbVersionsSeen.slice(0, 2), [sha1, sha2]);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #47: MediaViewer suspends shortcuts while dialog is open, ignores modifier combos, and lets Space activate buttons.
  {
    const wav = Buffer.alloc(44);
    wav.write('RIFF', 0); wav.writeUInt32LE(36, 4); wav.write('WAVEfmt ', 8);
    wav.writeUInt32LE(16, 16); wav.writeUInt16LE(1, 20); wav.writeUInt16LE(1, 22);
    wav.writeUInt32LE(8000, 24); wav.writeUInt32LE(8000, 28); wav.writeUInt16LE(1, 32);
    wav.writeUInt16LE(8, 34); wav.write('data', 36); wav.writeUInt32LE(0, 40);

    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [makeItem({ id: 'f_wav', name: 'beep.wav', path: 'beep.wav', size_bytes: wav.length, mime: 'audio/wav' })],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/content') {
        await route.fulfill({ status: 200, contentType: 'audio/wav', body: wav });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("beep.wav")').click();
    await page.locator('.viewer-audio').waitFor();

    // 1. Escape closes the foreground Delete dialog while keeping MediaViewer open
    await page.locator('.viewer-header button[aria-label="Delete beep.wav"]').click();
    await page.locator('dialog.workspace-dialog').waitFor();
    await page.keyboard.press('Escape');
    await page.waitForTimeout(100);
    assert.equal(await page.locator('dialog.workspace-dialog').isVisible(), false, 'Escape must close foreground dialog');
    assert.equal(await page.locator('.viewer-backdrop').isVisible(), true, 'MediaViewer must stay open after dismissing dialog');

    // 2. Meta+D must not start a download
    await page.keyboard.press('Meta+d');
    await page.waitForTimeout(150);
    assert.equal(await page.locator('.upload-tray').count(), 0, 'Meta+D must not trigger download');

    // 3. Space on focused button activates the button instead of play/pause
    await page.getByRole('button', { name: 'Toggle file details' }).focus();
    await page.keyboard.press('Space');
    await page.locator('.viewer-info-panel').waitFor();

    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #49: Toggling sync_mode inside MediaViewer preserves zoom and avoids minting a new media ticket.
  {
    let syncMode = 'offline';
    let ticketCalls = 0;
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        if (req.headers()['authorization'] === 'Bearer test-tok') {
          await route.fulfill({ json: { ...BASE_HEALTH, tailnet_user: null } });
        } else {
          await route.fulfill({ status: 401, json: { error: { code: 'ERR_UNAUTHORIZED', message: 'auth required', retryable: false, details: {} } } });
        }
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [makeItem({ id: 'f_pic', name: 'photo.png', path: 'photo.png', size_bytes: 120, mime: 'image/png', sync_mode: syncMode, sync_mode_inherited: true })],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/thumbnail') {
        await route.fulfill({ status: 200, contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="8" height="8"/>' });
        return true;
      }
      if (url.pathname === '/v1/files/media-ticket' && req.method() === 'POST') {
        ticketCalls++;
        await route.fulfill({
          status: 201,
          json: {
            ticket: `tk_${ticketCalls}`,
            content_url: `/v1/files/content?path=photo.png&disposition=inline&ticket=tk_${ticketCalls}`,
            preview_url: `/v1/files/thumbnail?path=photo.png&size=1600&ticket=tk_${ticketCalls}`,
            expires_at: '2099-01-01T00:00:00Z',
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/content') {
        await route.fulfill({ status: 200, contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="200" height="200"/>' });
        return true;
      }
      if (url.pathname === '/v1/files/sync-mode' && req.method() === 'PUT') {
        syncMode = req.postDataJSON().sync_mode;
        await route.fulfill({
          json: {
            item: makeItem({ id: 'f_pic', name: 'photo.png', path: 'photo.png', size_bytes: 120, mime: 'image/png', sync_mode: syncMode, sync_mode_inherited: false }),
            affected_count: 1,
          },
        });
        return true;
      }
      return false;
    });

    await page.addInitScript(() => localStorage.setItem('taildrive_bearer_token', 'test-tok'));
    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("photo.png")').click();
    await page.locator('.viewer-img').waitFor();
    await page.getByRole('button', { name: 'Zoom in' }).click();
    await page.locator('.viewer-pill-btn:has-text("100%")').waitFor();
    const ticketsBefore = ticketCalls;
    await page.getByRole('button', { name: 'Toggle file details' }).click();
    await page.locator('.viewer-sync-opt:has-text("Online-only")').click();
    await page.locator('.toast:has-text("Online-only")').waitFor();
    assert.equal((await page.locator('.viewer-pill-btn').textContent())?.trim(), '100%', 'zoom must be preserved on sync-mode toggle');
    assert.equal(ticketCalls, ticketsBefore, 'must not mint a new media ticket when content is unchanged');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #44: Large-file (>256 MiB) stream downloads invoke onApiError on 401 and retry transient failures.
  {
    let healthCalls = 0;
    let rejectAuth = false;
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        healthCalls++;
        if (!rejectAuth && req.headers()['authorization'] === 'Bearer test-tok') {
          await route.fulfill({ json: { ...BASE_HEALTH, tailnet_user: null } });
        } else {
          await route.fulfill({ status: 401, json: { error: { code: 'ERR_UNAUTHORIZED', message: 'auth required', retryable: false, details: {} } } });
        }
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [makeItem({ id: 'f_huge', name: 'huge.iso', path: 'huge.iso', size_bytes: 300 * 1024 * 1024, mime: 'application/octet-stream' })],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/stream-ticket' && req.method() === 'POST') {
        rejectAuth = true;
        await route.fulfill({ status: 401, json: { error: { code: 'ERR_UNAUTHORIZED', message: 'authentication required', retryable: false, details: {} } } });
        return true;
      }
      return false;
    });

    await page.addInitScript(() => localStorage.setItem('taildrive_bearer_token', 'test-tok'));
    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("huge.iso")').waitFor();
    const healthBefore = healthCalls;
    await page.getByRole('button', { name: 'More actions for huge.iso' }).click();
    await page.getByRole('menuitem', { name: 'Download' }).click();
    await page.locator('#taildrive-token').waitFor({ timeout: 3000 });
    assert.ok(healthCalls > healthBefore, '401 on stream-ticket must trigger re-auth probe');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // A large download that fails temporarily retries its ticket and starts the browser download only once.
  {
    let ticketCalls = 0;
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, _req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: { ...BASE_HEALTH, tailnet_user: null } });
      } else if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
      } else if (url.pathname === '/v1/files') {
        await route.fulfill({
          json: { path: '', items: [makeItem({ name: 'huge.iso', size_bytes: 300 * 1024 * 1024 })], next_cursor: null },
        });
      } else if (url.pathname === '/v1/files/stream-ticket') {
        if (++ticketCalls === 1) {
          await route.fulfill({ status: 503, json: { error: { code: 'ERR_BUSY', message: 'busy', retryable: true, details: {} } } });
        } else {
          await route.fulfill({ status: 201, json: { ticket: 'tk', expires_at_unix: 4070908800 } });
        }
      } else {
        return false;
      }
      return true;
    });

    await page.addInitScript(() => {
      localStorage.setItem('taildrive_bearer_token', 'test-tok');
      window.savedLinks = [];
      HTMLAnchorElement.prototype.click = function click() { window.savedLinks.push(this.href); };
    });
    await page.goto(origin + '/');
    await page.getByRole('button', { name: 'More actions for huge.iso' }).click();
    await page.getByRole('menuitem', { name: 'Download' }).click();
    await page.waitForFunction(() => window.savedLinks.length > 0);
    await page.waitForTimeout(1500);
    assert.equal(ticketCalls, 2, 'a temporary ticket failure must be retried once');
    assert.equal(await page.evaluate(() => window.savedLinks.length), 1, 'the browser download must start exactly once');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #54: MIME types with parameters (charset) are normalized before preview and thumbnail classification.
  {
    const thumbPaths = [];
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [
              makeItem({ id: 'f_svg', name: 'charset-svg', path: 'charset-svg', size_bytes: 52, mime: 'image/svg+xml; charset=utf-8' }),
              makeItem({ id: 'f_json', name: 'charset-json', path: 'charset-json', size_bytes: 16, mime: 'application/json; charset=utf-8' }),
            ],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files/thumbnail') {
        thumbPaths.push(url.searchParams.get('path'));
        await route.fulfill({ status: 415, json: { error: { code: 'ERR_UNSUPPORTED_MEDIA', message: 'unsupported', retryable: false, details: {} } } });
        return true;
      }
      if (url.pathname === '/v1/files/content') {
        const p = url.searchParams.get('path');
        const body = p === 'charset-svg' ? '<svg xmlns="http://www.w3.org/2000/svg"/>' : '{"ok":true}';
        await route.fulfill({ status: 200, contentType: 'text/plain', body });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("charset-svg")').click();
    await page.locator('.viewer-text:has-text("<svg")').waitFor({ timeout: 2000 });
    await page.getByRole('button', { name: 'Close viewer' }).click();
    await page.locator('.file-name-text:has-text("charset-json")').click();
    await page.locator('.viewer-text:has-text("ok")').waitFor({ timeout: 2000 });
    await page.getByRole('button', { name: 'Close viewer' }).click();
    assert.deepEqual(thumbPaths, [], 'image/svg+xml; charset=utf-8 must not request thumbnails');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #55: Upload queue NFC-normalizes NFD filenames for conflict dedup and overwrite quota math.
  {
    const nfcName = 'caf\u00e9.txt';
    const nfdName = 'cafe\u0301.txt';
    const stallResolvers = [];
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({
          json: {
            ...BASE_HEALTH,
            quota: {
              used_bytes: 950,
              limit_bytes: 1000,
              remaining_bytes: 50,
              disk_free_bytes: null,
              disk_floor_bytes: 10,
              status: 'warn',
            },
          },
        });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({
          json: {
            path: '',
            items: [makeItem({ id: 'f_nfc', name: nfcName, path: nfcName, size_bytes: 200 })],
            next_cursor: null,
          },
        });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'PUT') {
        await new Promise((r) => stallResolvers.push(r));
        await route.fulfill({
          status: 200,
          json: {
            item: makeItem({ id: 'f_nfc', name: nfcName, path: nfcName, size_bytes: 100 }),
            quota: BASE_HEALTH.quota,
          },
        }).catch(() => {});
        return true;
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator(`.file-name-text[title="${nfcName}"]`).waitFor();
    // Overwriting existing 200-byte NFC file with 100-byte NFD file has 0 net growth (fits in 50B remaining quota),
    // and queuing both NFD and NFC versions simultaneously must deduplicate to 1 task.
    await page.locator('input[type="file"]').setInputFiles([
      { name: nfdName, mimeType: 'text/plain', buffer: Buffer.alloc(100, 0x61) },
      { name: nfcName, mimeType: 'text/plain', buffer: Buffer.alloc(100, 0x62) },
    ]);
    await page.waitForTimeout(200);
    const quotaDialogVisible = await page.locator('dialog.workspace-dialog').isVisible();
    const trayCount = await page.locator('.upload-item').count();
    for (const r of stallResolvers) r();
    assert.equal(quotaDialogVisible, false, 'NFD overwrite must subtract existing NFC file size from quota growth');
    assert.equal(trayCount, 1, 'NFD and NFC equivalent filenames must deduplicate in upload queue');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #51: Reconnecting or refreshing Storage Status in Bearer mode uses stored token directly without a spurious 401.
  {
    const healthStatuses = [];
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        if (req.headers()['authorization'] === 'Bearer valid-tok') {
          healthStatuses.push(200);
          await route.fulfill({ json: { ...BASE_HEALTH, tailnet_user: null } });
        } else {
          healthStatuses.push(401);
          await route.fulfill({ status: 401, json: { error: { code: 'ERR_UNAUTHORIZED', message: 'auth required', retryable: false, details: {} } } });
        }
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        await route.fulfill({ json: { path: '', items: [], next_cursor: null } });
        return true;
      }
      return false;
    });

    await page.addInitScript(() => localStorage.setItem('taildrive_bearer_token', 'valid-tok'));
    await page.goto(origin + '/');
    await page.locator('text=This folder is empty').waitFor();
    await page.locator('.rail-nav button:has-text("Storage Status")').click();
    await page.getByRole('button', { name: 'Refresh' }).click();
    await page.waitForTimeout(200);
    assert.ok(healthStatuses.length >= 2, 'expected initial probe + refresh probe');
    assert.equal(healthStatuses.includes(401), false, `expected zero 401 probes, got ${JSON.stringify(healthStatuses)}`);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // A stale stored token must not block Tailscale sign-in, which the server checks first, and is then forgotten.
  {
    const authorization = [];
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        authorization.push(req.headers()['authorization'] ?? null);
        await route.fulfill({ json: BASE_HEALTH });
      } else if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
      } else if (url.pathname === '/v1/files') {
        authorization.push(req.headers()['authorization'] ?? null);
        await route.fulfill({ json: { path: '', items: [], next_cursor: null } });
      } else {
        return false;
      }
      return true;
    });

    await page.addInitScript(() => localStorage.setItem('taildrive_bearer_token', 'stale-tok'));
    await page.goto(origin + '/');
    await page.locator('text=This folder is empty').waitFor();
    assert.equal(await page.locator('#taildrive-token').count(), 0, 'Tailscale sign-in must not ask for a token');
    assert.equal(authorization[0], 'Bearer stale-tok');
    assert.ok(authorization.length > 1 && authorization.slice(1).every((value) => value === null), 'the stale token must not be sent again');
    assert.equal(await page.evaluate(() => localStorage.getItem('taildrive_bearer_token')), null);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #52: Going offline during an in-flight folder load exits the toolbar "Loading…" state.
  {
    let releaseSlow;
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, req, url) => {
      if (url.pathname === '/v1/health') {
        await route.fulfill({ json: BASE_HEALTH });
        return true;
      }
      if (url.pathname === '/v1/shares') {
        await route.fulfill({ json: { items: [] } });
        return true;
      }
      if (url.pathname === '/v1/files' && req.method() === 'GET') {
        const p = url.searchParams.get('path') || '';
        if (p === '') {
          await route.fulfill({
            json: {
              path: '',
              items: [makeItem({ id: 'd_slow', name: 'slowdir', path: 'slowdir', type: 'folder', size_bytes: 0, mime: null, sha256: null, etag: null })],
              next_cursor: null,
            },
          });
          return true;
        }
        if (p === 'slowdir') {
          await new Promise((r) => { releaseSlow = r; });
          await route.abort('failed').catch(() => {});
          return true;
        }
      }
      return false;
    });

    await page.goto(origin + '/');
    await page.locator('.file-name-text:has-text("slowdir")').click();
    await page.locator('.folder-count:has-text("Loading")').waitFor();
    await context.setOffline(true);
    await page.locator('text=Folder unavailable offline').waitFor();
    const toolbarText = (await page.locator('.folder-count').textContent())?.trim();
    releaseSlow?.();
    assert.equal(toolbarText, '', 'an uncached offline folder must show neither a loading indicator nor an item count');
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #50: Mobile file table (<= 640px) renders More actions button without clipping inside its cell.
  {
    const { context, page, pageErrors } = await newMockPage(
      browser,
      origin,
      async (route, _req, url) => {
        if (url.pathname.startsWith('/v1/files/thumbnail')) {
          await route.fulfill({ contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg"/>' });
          return true;
        }
        return false;
      },
      { viewport: { width: 390, height: 844 } },
    );

    await page.goto(origin + '/?ui_fixture=1');
    await page.waitForFunction(() => typeof window.__SET_UI_STATE__ === 'function');
    await page.evaluate(() => window.__SET_UI_STATE__('populated'));
    await page.getByRole('button', { name: 'Close details' }).click();
    const box = await page.evaluate(() => {
      const td = document.querySelector('.file-row td:last-child');
      const btn = td?.querySelector('[data-menu-trigger]');
      if (!td || !btn) return null;
      const t = td.getBoundingClientRect();
      const b = btn.getBoundingClientRect();
      return { tdLeft: t.left, tdRight: t.right, btnLeft: b.left, btnRight: b.right };
    });
    assert.ok(box, 'expected actions cell and button');
    assert.ok(box.btnLeft >= box.tdLeft - 0.5, `button left (${box.btnLeft}) clipped by cell left (${box.tdLeft})`);
    assert.ok(box.btnRight <= box.tdRight + 0.5, `button right (${box.btnRight}) clipped by cell right (${box.tdRight})`);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #53: Inspector fills viewport width on 361-767px viewports when content pane is hidden.
  {
    const { context, page, pageErrors } = await newMockPage(
      browser,
      origin,
      async (route, _req, url) => {
        if (url.pathname.startsWith('/v1/files/thumbnail')) {
          await route.fulfill({ contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg"/>' });
          return true;
        }
        return false;
      },
      { viewport: { width: 700, height: 900 } },
    );

    await page.goto(origin + '/?ui_fixture=1');
    await page.waitForFunction(() => typeof window.__SET_UI_STATE__ === 'function');
    await page.evaluate(() => window.__SET_UI_STATE__('populated'));
    const rect = await page.locator('.inspector').boundingBox();
    assert.ok(rect && rect.width >= 699, `expected inspector to fill 700px viewport, got ${rect?.width}`);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  // Regression #56: WorkspaceDialog resets UA <dialog> padding so header/footer span edge-to-edge.
  {
    const { context, page, pageErrors } = await newMockPage(browser, origin, async (route, _req, url) => {
      if (url.pathname.startsWith('/v1/files/thumbnail')) {
        await route.fulfill({ contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg"/>' });
        return true;
      }
      return false;
    });

    await page.goto(origin + '/?ui_fixture=1');
    await page.waitForFunction(() => typeof window.__SET_UI_STATE__ === 'function');
    await page.evaluate(() => window.__SET_UI_STATE__('populated'));
    await page.getByRole('button', { name: 'New Folder' }).click();
    const pad = await page.evaluate(() => {
      const dlg = document.querySelector('dialog.modal-card');
      if (!dlg) return null;
      const cs = getComputedStyle(dlg);
      return [cs.paddingTop, cs.paddingRight, cs.paddingBottom, cs.paddingLeft];
    });
    assert.deepEqual(pad, ['0px', '0px', '0px', '0px'], `expected 0px dialog padding, got ${JSON.stringify(pad)}`);
    assert.deepEqual(pageErrors, []);
    await context.close();
    passed++;
  }

  console.log('UI cases passed: ' + passed);
} finally {
  await browser?.close();
  server.close();
}
