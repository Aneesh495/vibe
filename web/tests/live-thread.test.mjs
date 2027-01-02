import assert from 'node:assert/strict';
import { test } from 'node:test';
import { chromium } from 'playwright';
import { createServer } from 'vite';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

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

test('separate Chromium tabs share durable outbox mutations through real Web Locks', async () => {
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try {
    await server.listen();
    const {port}=server.httpServer.address();
    const url='http://127.0.0.1:'+port+'/tests/shared-outbox.html';
    browser=await chromium.launch();
    const context=await browser.newContext();
    const a=await context.newPage(), b=await context.newPage();
    await Promise.all([a.goto(url),b.goto(url)]);
    await Promise.all([a.waitForFunction(()=>typeof window.fixtureSharedEnqueue==='function'),
      b.waitForFunction(()=>typeof window.fixtureSharedEnqueue==='function')]);
    assert.equal(await a.evaluate(()=>isSecureContext&&typeof navigator.locks.request==='function'),true);
    assert.deepEqual(await Promise.all([a.evaluate(()=>window.fixtureSharedEnqueue('first')),
      b.evaluate(()=>window.fixtureSharedEnqueue('second'))]),[true,true]);
    assert.deepEqual((await a.evaluate(()=>window.fixtureSharedPending())).sort(),['first','second']);
    assert.deepEqual(await a.evaluate(()=>window.fixtureSharedSettle('first')),{removed:true,durable:true});
    assert.equal(await b.evaluate(()=>window.fixtureSharedEnqueue('third')),true);
    assert.deepEqual((await b.evaluate(()=>window.fixtureSharedPending())).sort(),['second','third']);

    await a.evaluate(()=>window.fixtureDrainStart());
    await a.waitForFunction(()=>window.fixtureDrainActive());
    await b.evaluate(()=>window.fixtureDrainStart());
    // Query the browser lock state instead of relying on sleep timing.
    await b.waitForFunction(async()=> (await navigator.locks.query()).pending.some(x=>x.name.endsWith(':outbox:drain')));
    assert.equal(await b.evaluate(()=>window.fixtureDrainActive()),false);
    await a.evaluate(()=>window.fixtureDrainRelease());
    await b.waitForFunction(()=>window.fixtureDrainActive());
    await b.evaluate(()=>window.fixtureDrainRelease());
    await b.waitForFunction(()=>!window.fixtureDrainActive());

    const unsupported=await b.evaluate(()=>window.fixtureWithoutLocks());
    assert.deepEqual(unsupported,{durable:false,ids:['memory-only']});
    assert.deepEqual((await a.evaluate(()=>window.fixtureSharedPending())).sort(),['second','third']);
  } finally {
    await browser?.close();
    await server.close();
  }
});

async function signInAndOpenActual(page, url) {
  await page.goto(url);
  await page.locator('form input').nth(2).fill('reader');
  await page.locator('input[type=password]').fill('test-fixture-only');
  await page.getByRole('button', { name: 'Sign In', exact: true }).click();
  await page.getByText('Actual room',{exact:true}).click();
}
test('unsupported browser lock shows reload risk, not server rejection, for offline pending send', async () => {
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html?durability=unsupported');
    await page.getByRole('alert',{name:'Outbox reload protection unavailable'}).waitFor({timeout:3000});
    await page.evaluate(()=>window.fixtureOffline());
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('only in this tab'); await composer.press('Enter');
    await page.getByText('only in this tab',{exact:true}).waitFor();
    await page.getByRole('status',{name:'PENDING_OUTBOX'}).waitFor();
    await page.getByText('1 pending · reload protection unavailable',{exact:true}).waitFor();
    assert.equal(await page.getByText(/will commit upon reconnect/).count(),0);
    assert.equal(await page.getByRole('status',{name:'FAILED'}).count(),0);
    await page.getByRole('button',{name:'Retry storage'}).click();
    await page.getByRole('alert',{name:'Outbox reload protection unavailable'}).waitFor();
    assert.equal(await page.evaluate(()=>window.fixtureReloadPending()),0);
  }finally{await browser?.close();await server.close();}
});
test('quota failure stays pending and retry persists original queue without transport',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    await page.evaluate(()=>{window.fixtureOffline();window.fixtureQuota(true);});
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('quota failed pending'); await composer.press('Enter');
    await page.getByRole('alert',{name:'Outbox reload protection unavailable'}).waitFor();
    await page.getByRole('status',{name:'PENDING_OUTBOX'}).waitFor();
    await page.getByText('1 pending · reload protection unavailable',{exact:true}).waitFor();
    await composer.fill('unsent draft');
    await page.evaluate(()=>window.fixtureQuota(false));
    await page.getByRole('button',{name:'Retry storage'}).click();
    await page.getByText('1 pending · saved on this device',{exact:true}).waitFor({timeout:3000});
    assert.equal(await page.getByRole('alert',{name:'Outbox reload protection unavailable'}).count(),0);
    assert.equal(await page.getByRole('status',{name:'COMMITTED'}).count(),0);
    assert.equal(await page.evaluate(()=>window.fixtureReloadPending()),1);
    assert.equal(await composer.inputValue(),'unsent draft');
  }finally{await browser?.close();await server.close();}
});

test('re-authenticate same account without reloading a tab-only queue',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html?durability=unsupported');
    await page.evaluate(()=>window.fixtureOffline());
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('preserve tab only through reconnect');await composer.press('Enter');
    await page.getByText('preserve tab only through reconnect',{exact:true}).waitFor();
    await page.getByRole('status',{name:'PENDING_OUTBOX'}).waitFor();
    await page.evaluate(()=>window.fixtureReconnectRequiresPassword());
    await page.getByRole('form',{name:'Resume existing account'}).waitFor({timeout:3000});
    await page.getByLabel('Sign in again as @reader to resume this queue.').fill('fixture-only');
    await page.getByRole('button',{name:'Resume session'}).click();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    assert.equal(await page.getByRole('status',{name:'COMMITTED'}).count(),0);
    await page.evaluate(()=>window.fixtureFinishSend());
    await page.getByRole('status',{name:'COMMITTED'}).waitFor();
    assert.equal(await page.getByRole('form',{name:'Resume existing account'}).count(),0);
    assert.equal(await page.getByText('preserve tab only through reconnect',{exact:true}).count(),1);
  }finally{await browser?.close();await server.close();}
});

test('a real outbox capacity rejection preserves exact composer text',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    assert.equal(await page.evaluate(()=>window.fixtureFillOutbox()),128);
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('  preserve rejected draft  ');
    await composer.press('Enter');
    await page.getByRole('alert',{name:'Message not queued'}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'  preserve rejected draft  ');
    assert.equal(await page.getByText('preserve rejected draft',{exact:true}).count(),0);
    assert.equal(await page.evaluate(()=>window.fixtureReloadPending()),128);
    // A real lock delays the capacity decision while the user edits.
    await page.evaluate(()=>window.fixtureHoldMutation());
    await composer.fill('second rejected text');await composer.press('Enter');
    await page.getByRole('button',{name:'Sending...'}).waitFor({timeout:3000});
    await composer.fill('newer unsent draft');
    await page.evaluate(()=>window.fixtureReleaseMutation());
    await page.getByRole('alert',{name:'Message not queued'}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'newer unsent draft');
    await page.getByRole('button',{name:'Restore unsent draft'}).click();
    assert.equal(await composer.inputValue(),'second rejected text');
    assert.equal(await page.evaluate(()=>window.fixtureReloadPending()),128);
    await page.getByText('Second room',{exact:true}).click();
    assert.equal(await composer.inputValue(),'');
    await composer.fill('different room draft');
    await page.getByText('Actual room',{exact:true}).click();
    assert.equal(await composer.inputValue(),'second rejected text');
    await page.getByText('Second room',{exact:true}).click();
    assert.equal(await composer.inputValue(),'different room draft');
  }finally{await browser?.close();await server.close();}
});

test('a queue-accepted send clears once even before its transport receipt',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('first submitted');await composer.press('Enter');
    await page.getByText('first submitted',{exact:true}).waitFor();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    await page.getByRole('button',{name:'Send',exact:true}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'');
    await composer.fill('next draft');
    await page.evaluate(()=>window.fixtureFinishSend());
    await page.getByRole('status',{name:'COMMITTED'}).waitFor();
    assert.equal(await composer.inputValue(),'next draft');
    assert.equal(await page.getByText('first submitted',{exact:true}).count(),1);
    await page.evaluate(()=>window.fixtureHoldMutation());
    await composer.fill('queued after lock');await composer.press('Enter');
    await page.getByRole('button',{name:'Sending...'}).waitFor({timeout:3000});
    await composer.fill('edited while acquiring lock');
    await page.evaluate(()=>window.fixtureReleaseMutation());
    await page.getByText('queued after lock',{exact:true}).waitFor();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    await page.getByRole('button',{name:'Send',exact:true}).waitFor({timeout:3000});
    assert.equal(await composer.inputValue(),'edited while acquiring lock');
    await page.evaluate(()=>window.fixtureFinishSend());
    assert.equal(await page.getByText('queued after lock',{exact:true}).count(),1);
  }finally{await browser?.close();await server.close();}
});

test('unsupported staged attachments cannot silently submit a partial text message',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();
    const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('text with metadata');
    await page.locator('input[type=file]').setInputFiles({name:'fixture.txt',mimeType:'text/plain',buffer:Buffer.from('fixture')});
    await page.getByText('fixture.txt',{exact:true}).waitFor();
    await composer.press('Enter');
    await page.getByRole('alert',{name:'Message not queued'}).waitFor();
    assert.equal(await composer.inputValue(),'text with metadata');
    assert.equal(await page.evaluate(()=>window.fixtureReloadPending()),0);
    assert.equal(await page.evaluate(()=>window.fixtureHasPendingSend()),false);
  }finally{await browser?.close();await server.close();}
});

test('reply composer retains conversation-scoped metadata through local acceptance and receipt',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(room=>window.fixtureReceive(room,'parent message'),room);
    await page.getByText('parent message',{exact:true}).waitFor();
    await page.getByTitle('Reply to message').click();
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('first reply');
    await page.getByText('Second room',{exact:true}).click();
    assert.equal(await page.getByRole('button',{name:'Remove staged reply'}).count(),0);
    await composer.fill('other draft');
    await page.getByText('Actual room',{exact:true}).click();
    assert.equal(await composer.inputValue(),'first reply');
    await page.getByRole('button',{name:'Remove staged reply'}).waitFor({timeout:3000});
    await composer.press('Enter');
    await page.getByText('first reply',{exact:true}).waitFor();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    assert.equal(await page.evaluate(()=>window.fixturePendingReply()),id);
    assert.equal(await composer.inputValue(),'');
    assert.equal(await page.getByRole('button',{name:'Remove staged reply'}).count(),0);
    await page.evaluate(()=>window.fixtureFinishSend());
    await page.getByRole('status',{name:'COMMITTED'}).waitFor();
    await page.getByText('Replying to friend: parent message',{exact:true}).waitFor();
    await page.getByText('Second room',{exact:true}).click();
    assert.equal(await composer.inputValue(),'other draft');
  }finally{await browser?.close();await server.close();}
});

test('an accepted reply cannot clear a newly staged reply while its queue lock was held',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const first=await page.evaluate(room=>window.fixtureReceive(room,'first parent'),room);
    await page.evaluate(room=>window.fixtureReceive(room,'second parent'),room);
    await page.getByText('second parent',{exact:true}).waitFor();
    await page.getByTitle('Reply to message').nth(0).click();
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('queued first response');
    await page.evaluate(()=>window.fixtureHoldMutation());
    await composer.press('Enter');
    await page.getByRole('button',{name:'Sending...'}).waitFor({timeout:3000});
    await page.getByTitle('Reply to message').nth(1).click();
    await composer.fill('new second response');
    await page.evaluate(()=>window.fixtureReleaseMutation());
    await page.getByText('queued first response',{exact:true}).waitFor();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    assert.equal(await page.evaluate(()=>window.fixturePendingReply()),first);
    await page.getByRole('button',{name:'Send',exact:true}).waitFor();
    assert.equal(await composer.inputValue(),'new second response');
    await page.getByText(/Replying to @friend: "second parent"/).waitFor();
    await page.evaluate(()=>window.fixtureFinishSend());
    await page.getByRole('status',{name:'COMMITTED'}).waitFor();
  }finally{await browser?.close();await server.close();}
});

test('initial login and registration wait for a correlated negotiated handshake',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    for(const registration of [false,true]){
      const page=await browser.newPage();
      await page.goto('http://127.0.0.1:'+port+'/tests/live-thread.html?handshake=held');
      if(registration)await page.getByRole('button',{name:"Don't have an account? Sign up"}).click();
      await page.locator('form input').nth(2).fill('reader');
      await page.locator('input[type=password]').fill('test-fixture-only');
      await page.getByRole('button',{name:registration?'Create Account':'Sign In',exact:true}).click();
      await page.waitForFunction(()=>window.fixtureInitialPending());
      // Exceed the prior UI's arbitrary 600ms delay while the actual ACK is held.
      await page.waitForTimeout(800);
      assert.deepEqual(await page.evaluate(()=>window.fixtureInitialCounts()),{login:0,register:0,closed:0});
      await page.evaluate(()=>window.fixtureCompleteInitial(true));
      await page.getByText('Actual room',{exact:true}).waitFor({timeout:3000});
      assert.deepEqual(await page.evaluate(()=>window.fixtureInitialCounts()),
                       {login:1,register:registration?1:0,closed:0});
      await page.close();
    }
  }finally{await browser?.close();await server.close();}
});

test('rejected initial handshake never sends credentials and closes the client before retry',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await page.goto('http://127.0.0.1:'+port+'/tests/live-thread.html?handshake=held');
    await page.locator('form input').nth(2).fill('reader');
    await page.locator('input[type=password]').fill('test-fixture-only');
    await page.getByRole('button',{name:'Sign In',exact:true}).click();
    await page.waitForFunction(()=>window.fixtureInitialPending());
    await page.evaluate(()=>window.fixtureCompleteInitial(false));
    await page.getByText(/Connection error:.*handshake/i).waitFor({timeout:3000});
    assert.deepEqual(await page.evaluate(()=>window.fixtureInitialCounts()),{login:0,register:0,closed:1});
    await page.evaluate(()=>window.fixtureImmediateInitial());
    await page.getByRole('button',{name:'Sign In',exact:true}).click();
    await page.getByText('Actual room',{exact:true}).waitFor({timeout:3000});
    assert.deepEqual(await page.evaluate(()=>window.fixtureInitialCounts()),{login:1,register:0,closed:1});
  }finally{await browser?.close();await server.close();}
});

async function fillCredentials(page) {
  await page.locator('form input').nth(2).fill('reader');
  await page.locator('input[type=password]').fill('test-fixture-only');
}
test('explicit secure and IPv6 local endpoints preserve the intended socket URL',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();const {port}=server.httpServer.address();
    browser=await chromium.launch();
    for(const [host,expected] of [
      ['wss://relay.example:9443/custom','wss://relay.example:9443/custom'],
      ['wss://relay.example','wss://relay.example/ws'],
      ['wss://relay.example/','wss://relay.example/'],
      ['::1','ws://[::1]:8080/ws'],
      ['127.0.0.1','ws://127.0.0.1:8080/ws'],
    ]){
      const page=await browser.newPage();
      await page.goto('http://127.0.0.1:'+port+'/tests/live-thread.html');
      await page.locator('form input').nth(0).fill(host);
      await fillCredentials(page);
      await page.getByRole('button',{name:'Sign In',exact:true}).click();
      await page.waitForFunction(()=>window.fixtureInitialEndpoints().length===1);
      assert.deepEqual(await page.evaluate(()=>window.fixtureInitialEndpoints()),[expected]);
      await page.close();
    }
  }finally{await browser?.close();await server.close();}
});

test('HTTPS login refuses insecure or credential-bearing URLs before connecting and accepts an explicit WSS path',async()=>{
  const directory=await mkdtemp(join(tmpdir(),'vibe-https-fixture-'));
  let browser,server;
  try{
    const key=join(directory,'key.pem'),cert=join(directory,'cert.pem');
    execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1','-subj','/CN=localhost','-keyout',key,'-out',cert],{stdio:'ignore'});
    server=await createServer({server:{host:'127.0.0.1',port:0,https:{key:await readFile(key),cert:await readFile(cert)}},logLevel:'error'});
    await server.listen();const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage({ignoreHTTPSErrors:true});
    await page.goto('https://127.0.0.1:'+port+'/tests/live-thread.html');
    await fillCredentials(page);
    const host=page.locator('form input').nth(0);
    for(const invalid of ['ws://relay.example/ws','wss://user:password@relay.example/ws','https://relay.example/ws','wss://relay.example/ws?token=fixture','wss://relay.example:0/ws']){
      await host.fill(invalid);
      await page.getByRole('button',{name:'Sign In',exact:true}).click();
      await page.getByText(/Connection error:/).waitFor({timeout:3000});
      assert.deepEqual(await page.evaluate(()=>window.fixtureInitialEndpoints()),[]);
    }
    await host.fill('wss://relay.example:9443/custom');
    await page.getByRole('button',{name:'Sign In',exact:true}).click();
    await page.waitForFunction(()=>window.fixtureInitialEndpoints().length===1);
    assert.deepEqual(await page.evaluate(()=>window.fixtureInitialEndpoints()),['wss://relay.example:9443/custom']);
    const another=await browser.newPage({ignoreHTTPSErrors:true});
    await another.goto('https://127.0.0.1:'+port+'/tests/live-thread.html');
    await fillCredentials(another);
    await another.locator('form input').nth(0).fill('relay.example');
    await another.locator('form input').nth(1).fill('8443');
    await another.getByRole('button',{name:'Sign In',exact:true}).click();
    await another.waitForFunction(()=>window.fixtureInitialEndpoints().length===1);
    assert.deepEqual(await another.evaluate(()=>window.fixtureInitialEndpoints()),['wss://relay.example:8443/ws']);
  }finally{await browser?.close();await server?.close();await rm(directory,{recursive:true,force:true});}
});


test('reaction controls send explicit live commands and display only confirmed state',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(room=>window.fixtureReceive(room,'reaction parent'),room);
    await page.getByText('reaction parent',{exact:true}).waitFor();
    const quick=page.getByRole('button',{name:'👍',exact:true});
    await quick.click();
    await page.waitForFunction(()=>window.fixtureHasPendingSend(),undefined,{timeout:3000});
    assert.deepEqual(await page.evaluate(()=>window.fixturePendingReaction()),{type:0x33,conversationId:room,messageId:id,emoji:'👍'});
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
    assert.equal(await quick.isDisabled(),true);
    await page.evaluate(()=>window.fixtureFinishReaction(true,20));
    const pill=page.getByTitle('Reaction 👍 (1)');
    await pill.waitFor();
    assert.equal(await quick.getAttribute('aria-pressed'),'true');
    await pill.click();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    assert.equal((await page.evaluate(()=>window.fixturePendingReaction())).type,0x34);
    await page.evaluate(()=>window.fixtureFinishReaction(true,21));
    await pill.waitFor({state:'detached'});
    assert.equal(await quick.getAttribute('aria-pressed'),'false');
    await page.evaluate(([room,id])=>window.fixtureReceiveReaction(room,id,true,25),[room,id]);
    await pill.waitFor();
    assert.equal(await quick.getAttribute('aria-pressed'),'false'); // another actor
    await quick.click();
    await page.waitForFunction(()=>window.fixtureHasPendingSend());
    await page.evaluate(()=>window.fixtureFinishReaction(false,0));
    await page.getByRole('alert',{name:'Reaction not confirmed'}).waitFor();
    assert.equal(await quick.getAttribute('aria-pressed'),'false');
    assert.equal(await pill.count(),1);
    await page.evaluate(()=>window.fixtureOffline());
    await page.waitForFunction(()=>document.querySelector('button[title="Reaction requires a live committed message"]')?.disabled===true);
    assert.equal(await quick.isDisabled(),true);
  }finally{await browser?.close();await server.close();}
});

test('a pending reaction stays scoped to its original conversation',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    await page.evaluate(room=>window.fixtureReceive(room,'scope parent'),room);
    await page.getByText('scope parent',{exact:true}).waitFor();
    await page.getByRole('button',{name:'👍',exact:true}).click();
    await page.waitForFunction(()=>window.fixtureHasPendingSend(),undefined,{timeout:3000});
    await page.getByText('Second room',{exact:true}).click();
    await page.evaluate(()=>window.fixtureFinishReaction(false,0));
    assert.equal(await page.getByRole('alert',{name:'Reaction not confirmed'}).count(),0);
    await page.getByText('Actual room',{exact:true}).click();
    await page.getByRole('alert',{name:'Reaction not confirmed'}).waitFor();
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
  }finally{await browser?.close();await server.close();}
});

test('reaction snapshot repairs an open cached thread and retains a newer local removal',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(room=>window.fixtureReceive(room,'cached parent'),room);
    await page.getByText('cached parent',{exact:true}).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,true,20),[room,id]);
    await page.getByTitle('Reaction 👍 (1)').waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],25),[room,id]);
    await page.getByTitle('Reaction 👍 (1)').waitFor({state:'detached'});
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,true,23),[room,id]);
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,['friend'],30),[room,id]);
    await page.getByTitle('Reaction 👍 (1)').waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,false,32),[room,id]);
    await page.getByTitle('Reaction 👍 (1)').waitFor({state:'detached'});
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,['friend'],31),[room,id]);
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
  }finally{await browser?.close();await server.close();}
});

test('bounded unavailable reaction state preserves visible counts and prevents ambiguous toggles',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try {
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(room=>window.fixtureReceive(room,'bounded reaction parent'),room);
    await page.getByText('bounded reaction parent',{exact:true}).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,true,20),[room,id]);
    const pill=page.getByTitle('Reaction 👍 (1)');
    await pill.waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],30,true),[room,id]);
    const stale=page.getByRole('status',{name:'Reaction state unavailable'});
    await stale.waitFor({timeout:2000});
    assert.equal(await pill.count(),1);
    assert.equal(await pill.isDisabled(),true);
    assert.equal(await page.getByRole('button',{name:'Refresh reactions'}).isDisabled(),true);
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,['friend'],31),[room,id]);
    await stale.waitFor({state:'detached'});
    assert.equal(await pill.isDisabled(),false);
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],30,true),[room,id]);
    assert.equal(await stale.count(),0);
  } finally {await browser?.close();await server.close();}
});

test('explicit selected reaction refresh preserves stale counts until authoritative reply',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen(); const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html?refresh=supported');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(room=>window.fixtureReceive(room,'selected cached parent'),room);
    await page.getByText('selected cached parent',{exact:true}).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,true,20),[room,id]);
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],30,true),[room,id]);
    const stale=page.getByRole('status',{name:'Reaction state unavailable'});
    await stale.waitFor();
    const refresh=page.getByRole('button',{name:'Refresh reactions'});
    assert.equal(await refresh.isDisabled(),false);
    await refresh.click();
    assert.deepEqual(await page.evaluate(()=>window.fixtureSelectedRefreshes()),[id]);
    assert.equal(await refresh.isDisabled(),true);
    assert.equal(await refresh.getAttribute('aria-busy'),'true');
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),1);
    assert.equal(await stale.count(),1);
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],31,false,true),[room,id]);
    await stale.waitFor({state:'detached'});
    await page.waitForFunction(()=>!document.querySelector('[aria-label="Refresh reactions"]').disabled);
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
    // An unchanged receipt resolves without an actor mutation or delivery ACK.
    await refresh.click();
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,[],31,false,true),[room,id]);
    await page.waitForFunction(()=>!document.querySelector('[aria-label="Refresh reactions"]').disabled);
    await page.evaluate(()=>window.fixtureSelectedTimeout(200));
    await refresh.click();
    await page.getByText('Reaction refresh was not confirmed. Check the connection and try again.',{exact:true}).waitFor();
    assert.equal(await refresh.isDisabled(),false);
    // Timed-out correlation cannot overwrite the existing state.
    await page.evaluate(([r,m])=>window.fixtureReceiveReactionSnapshot(r,m,['friend'],32,false,true),[room,id]);
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
    await page.evaluate(()=>window.fixtureOffline());
    assert.equal(await refresh.isDisabled(),true);
  }finally{await browser?.close();await server.close();}
});

test('live edits and terminal deletion refresh messages, replies and staged quotes',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();const {port}=server.httpServer.address();
    browser=await chromium.launch();
    const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(r=>window.fixtureReceive(r,'Original parent'),room);
    await page.getByText('Original parent',{exact:true}).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceive(r,'Child reply',m),[room,id]);
    await page.getByText('Replying to friend: Original parent',{exact:true}).waitFor();
    await page.getByTitle('Reply to message').first().click();
    await page.getByText(/Replying to @friend: "Original parent"/).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveReaction(r,m,true,10),[room,id]);
    await page.getByTitle('Reaction 👍 (1)').waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveMutation(r,m,'Updated parent',20),[room,id]);
    await page.getByText('Updated parent',{exact:true}).waitFor();
    await page.getByText('Replying to friend: Updated parent',{exact:true}).waitFor();
    await page.getByText(/Replying to @friend: "Updated parent"/).waitFor();
    await page.getByText('Edited',{exact:true}).waitFor();
    await page.evaluate(([r,m])=>window.fixtureReceiveMutation(r,m,null,21,'owner'),[room,id]);
    await page.getByText('[Message deleted]',{exact:true}).waitFor();
    await page.getByText('Replying to a deleted message',{exact:true}).waitFor();
    await page.getByText('Reply target was deleted. Your draft text is unchanged.',{exact:true}).waitFor();
    assert.equal(await page.getByText('Updated parent',{exact:true}).count(),0);
    assert.equal(await page.getByRole('button',{name:'Remove staged reply'}).count(),0);
    assert.equal(await page.getByTitle('Reaction 👍 (1)').count(),0);
    await page.evaluate(([r,m])=>window.fixtureReceiveMutation(r,m,'Late mutation',22),[room,id]);
    assert.equal(await page.getByText('Late mutation',{exact:true}).count(),0);
  }finally{await browser?.close();await server.close();}
});


test('reconnected selected content updates the actual thread and staged reply without delivery ACK',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();const {port}=server.httpServer.address();
    browser=await chromium.launch();const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html?content=supported');
    const room='00000000-0000-4000-8000-000000000002';
    const id=await page.evaluate(r=>window.fixtureReceive(r,'Offline original'),room);
    await page.getByText('Offline original',{exact:true}).waitFor();
    await page.getByTitle('Reply to message').first().click();
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('draft survives reconnect');
    await page.evaluate(()=>window.fixtureReconnectContent());
    await page.waitForFunction(()=>window.fixtureContentRequests()===1);
    await page.evaluate(([r,m])=>window.fixtureContentSnapshot(r,m,'Offline edited',20),[room,id]);
    await page.getByText('Offline edited',{exact:true}).waitFor();
    await page.getByText(/Replying to @friend: "Offline edited"/).waitFor();
    assert.equal(await composer.inputValue(),'draft survives reconnect');
    await page.evaluate(()=>window.fixtureReconnectContent());
    await page.waitForFunction(()=>window.fixtureContentRequests()===2);
    await page.evaluate(([r,m])=>window.fixtureContentSnapshot(r,m,null,21,'owner'),[room,id]);
    await page.getByText('[Message deleted]',{exact:true}).waitFor();
    await page.getByText('Reply target was deleted. Your draft text is unchanged.',{exact:true}).waitFor();
    assert.equal(await composer.inputValue(),'draft survives reconnect');
    assert.equal(await page.evaluate(()=>window.fixtureContentAcks()),0);
  }finally{await browser?.close();await server.close();}
});


test('fresh negotiated replay renders edits and tombstones before the send ACK',async()=>{
  const server=await createServer({server:{host:'127.0.0.1',port:0},logLevel:'error'});
  let browser;
  try{
    await server.listen();const {port}=server.httpServer.address();
    browser=await chromium.launch();const page=await browser.newPage();
    await signInAndOpenActual(page,'http://127.0.0.1:'+port+'/tests/live-thread.html?replay=supported');
    const room='00000000-0000-4000-8000-000000000002';
    const composer=page.getByPlaceholder('Type a message (Enter to send)...');
    await composer.fill('preserved draft');
    await page.evaluate(r=>window.fixtureReplayContent(r,'Fresh edited message',20),room);
    await page.getByText('Fresh edited message',{exact:true}).waitFor();
    await page.evaluate(r=>window.fixtureReplayContent(r,null,21),room);
    await page.getByText('[Message deleted]',{exact:true}).waitFor();
    assert.equal(await composer.inputValue(),'preserved draft');
    assert.equal(await page.evaluate(()=>window.fixtureContentAcks()),2);
    assert.equal(await page.evaluate(()=>window.fixtureContentRequests()),0);
  }finally{await browser?.close();await server.close();}
});
