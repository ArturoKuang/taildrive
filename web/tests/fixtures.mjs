import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { chromium } from 'playwright';

// Only built assets. No Vite proxy, credentials or access to the live host.
const server = createServer(async (req, res) => {
  const path = req.url.startsWith('/?') ? '/index.html' : req.url;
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
server.listen(0, '127.0.0.1');
await once(server, 'listening');
const origin = 'http://127.0.0.1:' + server.address().port;
const states = {
  populated: '.inspector-title:has-text("s23")',
  empty: 'text=This folder is empty',
  loading: '.table-scroll[aria-busy=true]',
  error: '[role=alert]:has-text("503")',
  offline: 'text=Browsing cached files',
  extreme: '.inspector-title:has-text("Amended-Final-Signed.pdf")',
};
let browser;
try {
  browser = await chromium.launch();
  let count = 0;
  for (const [width, height] of [[1440, 900], [390, 844]]) {
    const page = await browser.newPage({ viewport: { width, height }, serviceWorkers: 'block' });
    const errors = [];
    page.setDefaultTimeout(5000);
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => {
      if (message.type() === 'error') errors.push(message.text());
    });
    await page.route('**/*', route => {
      const url = new URL(route.request().url());
      if (url.origin === origin && url.pathname.startsWith('/v1/files/thumbnail')) {
        return route.fulfill({ contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg"/>' });
      }
      if (url.origin === origin && (url.pathname === '/' || url.pathname.startsWith('/assets/'))) {
        return route.continue();
      }
      errors.push('Unexpected request ' + url.pathname);
      return route.abort();
    });
    for (const theme of ['light', 'dark']) {
      await page.emulateMedia({ colorScheme: theme });
      await page.goto(origin + '/?ui_fixture=1');
      await page.waitForFunction(() => typeof window.__SET_UI_STATE__ === 'function');
      for (const [state, selector] of Object.entries(states)) {
        await page.evaluate(s => window.__SET_UI_STATE__(s), state);
        await page.locator(selector).filter({ visible: true }).first().waitFor({ state: 'visible' });
        if (state === 'populated' || state === 'extreme') {
          await page.getByRole('button', { name: 'Close details' }).click();
          const row = page.locator('.file-name-text').filter({
            hasText: state === 'populated' ? 'Camera Uploads' : 'Amended-Final-Signed.pdf',
          });
          await row.waitFor();
          if (state === 'extreme') {
            assert.equal(await row.evaluate(el => el.scrollWidth <= el.clientWidth ||
              getComputedStyle(el).textOverflow === 'ellipsis'), true);
          }
        }
        const layout = await page.evaluate(() => ({
          theme: document.documentElement.dataset.theme,
          overflow: document.documentElement.scrollWidth > innerWidth,
        }));
        assert.deepEqual(layout, { theme, overflow: false }, [width, theme, state].join(' '));
        assert.deepEqual(errors, []);
        count++;
      }
    }
    await page.close();
  }
  console.log('UI cases passed: ' + count);
} finally {
  await browser?.close();
  server.close();
}
