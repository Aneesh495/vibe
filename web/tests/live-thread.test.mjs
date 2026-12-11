import assert from 'node:assert/strict';
import { test } from 'node:test';
import { chromium } from 'playwright';
import { createServer } from 'vite';

test('an incoming message updates the open thread without clearing a draft', async () => {
  const server = await createServer({ server: { host: '127.0.0.1', port: 0 }, logLevel: 'error' });
  let browser;
  try {
    await server.listen();
    const { port } = server.httpServer.address();
    browser = await chromium.launch();
    const page = await browser.newPage();
    const incoming = (room, content) => page.evaluate(([room, content]) => window.fixtureReceive(room, content), [room, content]);
    await page.goto('http://127.0.0.1:' + port + '/tests/live-thread.html');
    await page.locator('form input').nth(2).fill('reader');
    await page.locator('input[type=password]').fill('test-fixture-only');
    await page.getByRole('button', { name: 'Sign In', exact: true }).click();
    await page.getByText('Example room', { exact: true }).click();
    const composer = page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('draft in progress');
    await incoming('two', 'Unrelated update for the second room');
    await incoming('one', 'Fresh message from the other participant');
    await page.getByText('Fresh message from the other participant', { exact: true }).waitFor({ timeout: 3000 });
    assert.equal(await page.getByText('Unrelated update for the second room', { exact: true }).count(), 0);
    assert.equal(await composer.inputValue(), 'draft in progress');
  } finally {
    await browser?.close();
    await server.close();
  }
});
