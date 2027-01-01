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

test('receipt-only settlement refreshes the active thread and preserves a draft', async () => {
  const server = await createServer({ server: { host: '127.0.0.1', port: 0 }, logLevel: 'error' });
  let browser;
  try {
    await server.listen();
    const { port } = server.httpServer.address();
    browser = await chromium.launch();
    const page = await browser.newPage();
    await page.goto('http://127.0.0.1:' + port + '/tests/live-thread.html');
    await page.locator('form input').nth(2).fill('reader');
    await page.locator('input[type=password]').fill('test-fixture-only');
    await page.getByRole('button', { name: 'Sign In', exact: true }).click();
    await page.getByText('Example room', { exact: true }).click();
    const composer = page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('keep this draft');
    await page.evaluate(() => {
      window.fixtureQueue('one','pending-one','Locally queued send');
      window.fixtureQueue('two','pending-two','Other room send');
    });
    await page.getByText('Locally queued send',{exact:true}).waitFor();
    await page.getByText('⏳',{exact:true}).waitFor();
    await page.evaluate(() => window.fixtureSettle('two','pending-two',false));
    assert.equal(await page.getByText('Other room send',{exact:true}).count(),0);
    assert.equal(await composer.inputValue(),'keep this draft');
    await page.evaluate(() => window.fixtureSettle('one','pending-one',false));
    await page.getByText('✓',{exact:true}).waitFor({timeout:3000});
    await page.getByRole('status',{name:'COMMITTED'}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'keep this draft');
    await page.evaluate(() => {
      window.fixtureQueue('one','pending-three','Denied send');
      window.fixtureSettle('one','pending-three',true);
    });
    await page.getByText('Denied send',{exact:true}).waitFor({timeout:3000});
    await page.getByRole('status',{name:'FAILED'}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'keep this draft');
  } finally {
    await browser?.close();
    await server.close();
  }
});

test('direct SDK send shows pending before transport receipt and cannot clobber another thread', async () => {
  const server = await createServer({ server: { host: '127.0.0.1', port: 0 }, logLevel: 'error' });
  let browser;
  try {
    await server.listen();
    const { port } = server.httpServer.address();
    browser = await chromium.launch();
    const page = await browser.newPage();
    await page.goto('http://127.0.0.1:' + port + '/tests/live-thread.html');
    await page.locator('form input').nth(2).fill('reader');
    await page.locator('input[type=password]').fill('test-fixture-only');
    await page.getByRole('button', { name: 'Sign In', exact: true }).click();
    await page.getByText('Actual room', { exact: true }).click();
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('deferred actual send');
    await composer.press('Enter');
    await page.getByText('deferred actual send',{exact:true}).waitFor({timeout:3000});
    await page.getByRole('status',{name:'PENDING_OUTBOX'}).waitFor();
    await page.getByText('Second room',{exact:true}).click();
    await composer.fill('new room draft');
    await page.evaluate(()=>window.fixtureFinishSend());
    await page.getByRole('heading',{name:'Second room'}).waitFor();
    assert.equal(await page.getByText('deferred actual send',{exact:true}).count(),0);
    assert.equal(await composer.inputValue(),'new room draft');
    await page.getByText('Actual room',{exact:true}).click();
    await page.getByText('deferred actual send',{exact:true}).waitFor();
    await page.getByRole('status',{name:'COMMITTED'}).waitFor();
  } finally {
    await browser?.close();
    await server.close();
  }
});
