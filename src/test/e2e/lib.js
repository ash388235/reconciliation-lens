'use strict';
/* Tiny test harness for the Reconcile UI end-to-end scenarios (Playwright, headless Chrome/Chromium). */
const path = require('path');
const fs = require('fs');
const PW = process.env.PLAYWRIGHT_PATH || '/opt/node22/lib/node_modules/playwright';
const {chromium} = require(PW);

const BASE = (process.env.RECON_URL || 'http://localhost:8081').replace(/\/$/, '');
const SEC_BASE = (process.env.RECON_SEC_URL || 'http://localhost:8086').replace(/\/$/, '');
const CAP_BASE = (process.env.RECON_CAP_URL || 'http://localhost:8087').replace(/\/$/, '');
const SHOTS = process.env.SHOT_DIR || '/tmp/recon-e2e';
fs.mkdirSync(SHOTS, {recursive: true});

let browser;
async function launch() {
  if (browser) return browser;
  const exe = process.env.CHROME_PATH || (fs.existsSync('/usr/bin/google-chrome') ? '/usr/bin/google-chrome' : undefined);
  browser = await chromium.launch({executablePath: exe});
  return browser;
}

/** New page (1366 wide) that records console errors. The app asks in its own dialogs; native dialogs (none expected) are accepted. */
async function newPage(opts = {}) {
  const b = await launch();
  const ctx = await b.newContext({viewport: {width: 1366, height: 900}, httpCredentials: opts.user ? {username: opts.user, password: opts.password || 'pw'} : undefined, acceptDownloads: true});
  const page = await ctx.newPage();
  page.errors = [];
  page.on('console', m => { if (m.type() === 'error' && !/status of 40[134]/.test(m.text())) page.errors.push(m.text()); });
  page.on('pageerror', e => page.errors.push('pageerror: ' + e.message));
  page.on('dialog', d => d.accept());
  page.base = opts.base || BASE;
  page.go = async h => { await page.goto(page.base + '/' + h); await page.waitForSelector('main#app > *', {timeout: 15000}); };
  page.shot = async name => page.screenshot({path: path.join(SHOTS, name + '.png'), fullPage: true});
  return page;
}

async function api(base, p, opts = {}) {
  const headers = {...(opts.headers || {})};
  if (opts.user) headers.Authorization = 'Basic ' + Buffer.from(opts.user + ':' + (opts.password || 'pw')).toString('base64');
  if (opts.body && typeof opts.body !== 'string') { headers['Content-Type'] = 'application/json'; opts.body = JSON.stringify(opts.body); }
  const r = await fetch(base + '/api' + p, {...opts, headers});
  const t = await r.text();
  let j; try { j = JSON.parse(t); } catch { j = t; }
  if (!r.ok && !opts.allowError) throw new Error(`${opts.method || 'GET'} ${p} -> ${r.status} ${t.slice(0, 200)}`);
  return opts.allowError ? {status: r.status, body: j, headers: r.headers} : j;
}

/** Waits until a job is DONE (or FAILED). */
async function waitJob(base, id, opts = {}) {
  for (let i = 0; i < 120; i++) {
    const j = await api(base, '/jobs/' + id, opts);
    if (j.status === 'DONE' || j.status === 'FAILED' || j.status === 'CANCELLED') return j;
    await new Promise(r => setTimeout(r, 500));
  }
  throw new Error('job ' + id + ' did not finish');
}

function assert(cond, msg) { if (!cond) throw new Error('Assertion failed: ' + msg); }

const results = [];
/** Runs one scenario; never throws (records pass / fail). */
async function scenario(name, fn) {
  const t0 = Date.now();
  let page;
  try {
    await fn(async opts => (page = await newPage(opts)));
    if (page && page.errors.length) throw new Error('console errors: ' + page.errors.join(' | '));
    results.push({name, ok: true, ms: Date.now() - t0});
    console.log(`PASS  ${name} (${Date.now() - t0} ms)`);
  } catch (e) {
    results.push({name, ok: false, ms: Date.now() - t0, error: e.message});
    console.log(`FAIL  ${name}: ${e.message}`);
    if (page) try { await page.shot('FAIL-' + name.replace(/\W+/g, '_')); } catch { /* closed */ }
  } finally {
    if (page) try { await page.context().close(); } catch { /* closed */ }
  }
}

async function finish() {
  if (browser) await browser.close();
  const failed = results.filter(r => !r.ok);
  console.log(`\n${results.length - failed.length} passed, ${failed.length} failed. Screenshots in ${SHOTS}`);
  fs.writeFileSync(path.join(SHOTS, 'results.json'), JSON.stringify(results, null, 2));
  process.exitCode = failed.length ? 1 : 0;
}

module.exports = {BASE, SEC_BASE, CAP_BASE, SHOTS, newPage, api, waitJob, assert, scenario, finish};
