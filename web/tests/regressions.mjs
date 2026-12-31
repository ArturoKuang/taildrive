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

server.listen(0, '127.0.0.1');
await once(server, 'listening');
const origin = 'http://127.0.0.1:' + server.address().port;

let browser;
let passed = 0;

try {
  browser = await chromium.launch();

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

  console.log('UI cases passed: ' + passed);
} finally {
  await browser?.close();
  server.close();
}
