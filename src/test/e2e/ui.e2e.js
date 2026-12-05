'use strict';
/* End-to-end scenarios against a server with security off (default http://localhost:8081). */
const path = require('path');
const {BASE, api, waitJob, assert, scenario} = require('./lib');
const FIX = path.join(__dirname, 'fixtures');

async function demoJob(user) {
  const j = await api(BASE, '/demo', {method: 'POST', headers: user ? {'X-User': user} : {}});
  return waitJob(BASE, j.id);
}
const text = async (page, sel) => (await page.locator(sel).first().innerText()).replace(/\s+/g, ' ');

async function run() {
  let job;

  await scenario('01 run demo from the UI, overview: review bar, lineage, causes, provenance', async open => {
    const page = await open();
    await page.go('#/history');
    await page.click('#btn-demo');
    await page.waitForURL(/#\/job\/\w{8}$/);
    await page.waitForSelector('.reviewbar', {timeout: 20000});
    job = {id: page.url().split('/job/')[1]};
    await page.waitForSelector('#why .cause');
    const rb = await text(page, '.reviewbar');
    assert(/58 of 58 rows with differences still unexplained/.test(rb), 'review bar: ' + rb);
    assert(/RWA change is unexplained/.test(rb), 'headline unexplained delta');
    assert(await page.locator('.lineage .node').count() === 4, '4 lineage nodes');
    const first = await text(page, '#why .cause .lbl');
    assert(/COL0013/.test(first), 'top cause is COL0013: ' + first);
    assert(/Still unexplained/.test(await text(page, '#why .recon')), 'reconciliation shows unexplained after review');
    await page.click('#prov summary');
    const prov = await text(page, '#prov');
    assert(/SHA-256/.test(prov) && /trades_baseline\.txt/.test(prov) && /App version/.test(prov), 'provenance with file fingerprints');
    await page.shot('01-overview');
  });
  if (!job) job = await demoJob();

  await scenario('02 drill chain: portfolio P003 -> trades -> collateral -> security root cause', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}/feed/portfolio`);
    await page.waitForSelector('#grid table');
    await page.locator('#grid tr', {hasText: 'P003'}).locator('.drillbtn', {hasText: 'trades'}).first().click();
    await page.waitForSelector('#grid table');
    assert(/Basel trades where portfolio_id = P003/.test(await text(page, 'h1')), 'scoped title');
    await page.waitForSelector('#fwhy .recon');
    assert(/Basel portfolio P003/.test(await text(page, '#fwhy')), 'why panel explains P003');
    await page.locator('#grid tr', {hasText: 'TRD0000115'}).locator('.whybtn').click();
    await page.waitForSelector('h1:has-text("TRD0000115")');
    await page.waitForSelector('.step.root');
    const root = await text(page, '.step.root');
    assert(/SEC0005/.test(root), 'root cause is security SEC0005: ' + root);
    const crumbs = await text(page, '.crumbs');
    assert(/Overview/.test(crumbs) && /P003/.test(crumbs), 'breadcrumbs keep the drill path: ' + crumbs);
    await page.locator('.step.root a.key').click();
    await page.waitForSelector('h1:has-text("SEC0005")');
    assert(/price/.test(await text(page, '#fields')), 'security price change shown');
    await page.shot('02-security-row');
  });

  await scenario('03 cause scope: "Show these rows" opens exactly the driver rows (POST /rows keys)', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}`);
    await page.waitForSelector('#why .cause .bd:not(.hide)');
    await page.click('#why .cause .bd a:has-text("Show these 3")');
    await page.waitForSelector('#grid table');
    const n = await page.locator('#grid tbody tr').count();
    assert(n === 3, 'three rows, got ' + n);
    for (const k of ['TRD0000041', 'TRD0000266', 'TRD0000315']) assert(await page.locator('#grid', {hasText: k}).count() === 1, k);
    await page.shot('03-driver-scope');
  });

  await scenario('04 single row page (GET /row) and full source rows A/B side by side', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}/row/trades?k=TRD0000216`);
    await page.waitForSelector('h1:has-text("removed")');
    assert(/Values in the baseline/.test(await text(page, '#fields')), 'one-sided values with headers');
    assert(/counterparty/.test(await text(page, '#fields')), 'header names from /row');
    await page.click('#srcbtn');
    await page.waitForSelector('#src table');
    const src = await text(page, '#src');
    assert(/load_ts/.test(src) && /not compared/.test(src), 'ignored column shown: ' + src.slice(0, 200));
    assert(/no row with this key/.test(src), 'test run side missing');
    await page.go(`#/job/${job.id}/row/trades?k=TRD0000041`);
    await page.click('#srcbtn');
    await page.waitForSelector('#src table');
    assert(await page.locator('#src tr.chg').count() >= 3, 'changed columns highlighted');
    await page.shot('04-source-rows');
  });

  await scenario('05 issues tab: changed, removed and added rows in one grid', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}/feed/trades`);
    await page.waitForSelector('#grid table');
    assert(/All issues/.test(await text(page, '.tabs button.on')), 'issues tab is default');
    await page.selectOption('#f-size', '100');
    await page.waitForSelector('#grid table');
    const statuses = await page.locator('#grid tbody .badge').allInnerTexts();
    for (const s of ['changed', 'removed', 'added']) assert(statuses.includes(s), 'has ' + s);
    assert(await page.locator('#grid tr.onesided td.side-A').count() > 0, 'removed rows show baseline values');
  });

  await scenario('06 set user name (X-User), review a cause, a root cause, bulk rows and the whole feed', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}`);
    await page.click('#btn-user');
    await page.fill('#uname', 'Rita Reviewer');
    await page.click('#namef button[type=submit]');
    await page.waitForSelector('#user-name:has-text("Rita Reviewer")');
    // driver (cause) review
    await page.waitForSelector('#why .cause .bd:not(.hide)');
    await page.click('#why .cause .bd [data-ann-driver]');
    await page.click('#annf button[type=submit]');
    assert(/comment is required/i.test(await text(page, '#ann-err')), 'comment required');
    await page.check('#annf input[value=EXPECTED]');
    await page.fill('#ann-c', 'Collateral COL0013 became ineligible in release R26.12');
    await page.fill('#ann-t', 'RISK-101');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('.reviewbar');
    await page.waitForSelector('#why .cause .ann-EXPECTED');
    const rb = await text(page, '.reviewbar');
    assert(/55 of 58/.test(rb), 'three rows explained: ' + rb);
    // root cause (CAUSE) review from the chain
    const sec = page.locator('#why .cause', {hasText: 'SEC0005: price'});
    await sec.locator('.hd').click();
    await sec.locator('.bd [data-ann-cause][data-ann-key="SEC0005"]').first().click();
    await page.check('#annf input[value=EXPLAINED]');
    await page.fill('#ann-c', 'Market price move of SEC0005');
    await page.click('#annf button[type=submit]');
    await page.waitForFunction(() => +((/^(\d+) of 58/.exec(document.querySelector('.reviewbar').innerText.replace(/\s+/g, ' ')) || [])[1]) < 50, null, {timeout: 10000});
    // bulk: two rows on the trades issues grid
    await page.go(`#/job/${job.id}/feed/trades?tab=onlyA`);
    await page.waitForSelector('#grid input[data-selk]');
    const boxes = page.locator('#grid input[data-selk]');
    await boxes.nth(0).check(); await boxes.nth(1).check();
    await page.click('#bulk-sel');
    await page.check('#annf input[value=DEFECT]');
    await page.fill('#ann-c', 'Trades dropped by the new filter');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('#grid .ann-DEFECT');
    assert(await page.locator('#grid .ann-DEFECT').count() === 2, 'two rows marked DEFECT');
    // feed-level review on securities
    await page.go(`#/job/${job.id}/feed/securities`);
    await page.click('[data-ann-feed-all]');
    await page.check('#annf input[value=OPEN]');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('.annline .ann-OPEN');
    // history and author
    await page.go(`#/job/${job.id}/row/trades?k=TRD0000216`);
    await page.click('#annhist');
    await page.waitForSelector('#dlg[open] h2:has-text("Review history")');
    const hist = await text(page, '#dlg');
    assert(/Rita Reviewer/.test(hist) && /Defect/.test(hist), 'history shows author: ' + hist.slice(0, 200));
    await page.shot('06-review-history');
  });

  await scenario('07 sign-off: approve locks the run, reject unlocks it', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}`);
    await page.waitForSelector('#sof');
    await page.click('#sof [data-dec=APPROVED]');
    await page.waitForSelector('.badge.SO-APPROVED');
    assert(/Approved and locked/.test(await text(page, '#sopanel')), 'locked note');
    await page.waitForSelector('#why .cause .bd [data-ann-driver]');
    assert(await page.locator('#why .cause .bd [data-ann-driver]').isDisabled(), 'review disabled when locked');
    const r = await api(BASE, `/jobs/${job.id}/annotations`, {method: 'POST', body: {type: 'FEED', feed: 'trades', status: 'OPEN'}, allowError: true});
    assert(r.status === 409, 'server refuses annotation when locked: ' + r.status);
    await page.shot('07-approved');
    await page.click('#sof [data-dec=REJECTED]');
    assert(/reason to reject/.test(await text(page, '#so-err')), 'reject needs a comment');
    await page.fill('#so-c', 'Reopen: defect RISK-102 to be fixed');
    await page.click('#sof [data-dec=REJECTED]');
    await page.waitForSelector('.reviewbar .badge.SO-REJECTED');
    assert(await page.locator('#why .cause .bd [data-ann-driver]').first().isEnabled(), 'review enabled again');
    assert(/history \(2\)/i.test(await text(page, '#sopanel')), 'history');
  });

  let tplName = 'E2E Basel ' + Date.now().toString(36);
  await scenario('08 templates: save from run, versions, rule, run with uploaded sources, rule applied', async open => {
    const page = await open();
    await page.go(`#/job/${job.id}`);
    await page.click('#savetpl');
    await page.fill('#tpl-n', tplName);
    await page.fill('#tpl-c', 'first version');
    await page.click('#tplf button[type=submit]');
    await page.waitForSelector('#h-rules');
    assert(/v1/.test(await text(page, 'h1')), 'version 1');
    // add a rule for the risk-weight methodology change
    await page.click('#rules details summary');
    await page.selectOption('#rt', 'DRIVER');
    await page.selectOption('#rf', 'trades');
    await page.fill('#rk', 'OWN:risk_weight_pct,rwa');
    await page.fill('#rc', 'Risk-weight methodology change (release R26.12)');
    await page.click('#rulef button[type=submit]');
    await page.waitForSelector('#rules td:has-text("OWN:risk_weight_pct,rwa")');
    // run with a new upload for securities baseline (same file content works) and a run name
    const tA = (await api(BASE, `/jobs/${job.id}`)).feeds.find(f => f.id === 'securities');
    await page.locator('select[data-f=securities][data-s=testrun]').selectOption('upload');
    const fs = require('fs');
    const tmp = '/tmp/e2e_securities_testrun.tsv';
    const src = await api(BASE, `/jobs/${job.id}/source?feed=securities&key=SEC0005&side=B`);
    assert(src.found, 'source lookup');
    fs.copyFileSync(tA.testrun.location.replace(/^file:/, ''), tmp);
    await page.setInputFiles('input[type=file][data-f=securities][data-s=testrun]', tmp);
    await page.waitForSelector('.srcpick .better');
    await page.fill('#run-n', 'E2E template run');
    await page.click('#run-go');
    await page.waitForURL(/#\/job\/\w{8}$/);
    await page.waitForSelector('.reviewbar', {timeout: 20000});
    const sub = await text(page, '.pagehead .sub');
    assert(new RegExp('template ' + tplName).test(sub), 'job records template: ' + sub);
    await page.waitForSelector('#why .cause');
    const own = page.locator('#why .cause', {hasText: 'no linked reference change'});
    assert(/Expected/.test(await own.innerText()), 'rule review applied to the risk-weight cause');
    assert(/rule/.test(await own.locator('.ann').innerText()), 'badge says rule');
    await page.shot('08-template-run');
    // save as rule checkbox offered for template runs
    await own.locator('.hd').click();
    await own.locator('[data-ann-driver]').click();
    assert(await page.locator('#ann-rule').count() === 1, 'save-as-rule offered');
    await page.click('#dlg [data-close]');
  });

  await scenario('09 audit trail: events, filter by run, CSV', async open => {
    const page = await open();
    await page.go(`#/audit?job=${job.id}`);
    await page.waitForSelector('#aud table');
    const t = await text(page, '#aud');
    for (const ty of ['JOB_SUBMITTED', 'JOB_FINISHED', 'ANNOTATION', 'SIGNOFF']) assert(t.includes(ty), ty);
    assert(/Rita Reviewer/.test(t), 'X-User recorded');
    await page.click('#aud [data-raw="0"]');
    assert((await page.locator('#raw-0').innerText()).length > 2, 'raw details');
    const href = await page.getAttribute('#aud-csv', 'href');
    const r = await fetch(BASE + href);
    const csv = await r.text();
    assert(r.ok && csv.startsWith('at,type,user,jobId'), 'csv: ' + csv.slice(0, 60));
    await page.selectOption('#aud-t', 'SIGNOFF');
    await page.click('#audf button[type=submit]');
    await page.waitForURL(/type=SIGNOFF/);
    await page.waitForFunction(() => document.querySelectorAll('#aud tbody tr').length === 2, null, {timeout: 10000});
    await page.shot('09-audit');
  });

  await scenario('10 on-demand feeds: ON DEMAND status, "diff on drill", drilling diffs rows', async open => {
    const base = await api(BASE, `/jobs/${job.id}`);
    const setup = base.setup;
    setup.name = 'E2E on demand';
    setup.feeds.forEach(f => f.onDemand = ['collateral', 'securities'].includes(f.id));
    const j = await waitJob(BASE, (await api(BASE, '/jobs', {method: 'POST', body: setup})).id);
    const page = await open();
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('.lineage .node.ON_DEMAND');
    assert(await page.locator('.lineage .node.ON_DEMAND').count() === 2, 'two on-demand nodes');
    await page.go(`#/job/${j.id}/feed/trades`);
    await page.waitForSelector('#grid .drillbtn.pending');
    assert(/diff on drill/.test(await text(page, '#grid .drillbtn.pending')), 'diff on drill label');
    const before = (await api(BASE, `/jobs/${j.id}`)).feeds.find(f => f.id === 'collateral').diffedCount;
    const btn = page.locator('#grid .drillbtn.pending').first();
    const col = (await btn.innerText()).match(/COL\d+/)[0];
    await btn.click();
    await page.waitForSelector('#grid table');
    assert(new RegExp(col).test(await text(page, '#grid')), 'collateral row diffed on demand: ' + col);
    const after = await api(BASE, `/jobs/${j.id}`);
    assert(after.feeds.find(f => f.id === 'collateral').diffedCount > before, 'diffedCount grew');
    await page.shot('10-on-demand');
  });

  await scenario('11 setup wizard: upload, DATE/BOOLEAN types, per-side date format, advanced options, data quality', async open => {
    const page = await open();
    await page.go('#/new');
    await page.fill('#r-name', 'E2E data quality');
    await page.setInputFiles('.up-a', path.join(FIX, 'dq_base.csv'));
    await page.waitForSelector('.file.ok .name:has-text("dq_base.csv")');
    await page.setInputFiles('.up-b', path.join(FIX, 'dq_test.csv'));
    await page.waitForSelector('.file.ok .name:has-text("dq_test.csv")');
    await page.fill('.fname', 'dq');
    const keyBox = page.locator('tr[data-c="id"] input[data-k=key]');
    if (!(await keyBox.isChecked())) await keyBox.check();
    await page.locator('tr[data-c="amount"] select[data-k=type]').selectOption('NUMERIC');
    await page.locator('tr[data-c="trade_date"] select[data-k=type]').selectOption('DATE');
    await page.locator('tr[data-c="flag"] select[data-k=type]').selectOption('BOOLEAN');
    await page.locator('tr[data-c="trade_date"] [data-k=more]').click();
    await page.fill('[data-ck=dateFormatsB]', 'dd/MM/yyyy');
    await page.click('#colf button[type=submit]');
    assert(/1/.test(await text(page, 'tr[data-c="trade_date"] [data-k=more]')), 'advanced count shown');
    await page.locator('tr[data-c="name"] [data-k=more]').click();
    await page.fill('[data-ck=valueMap]', 'Bob2 => Bob');
    await page.click('#colf button[type=submit]');
    await page.click('details.adv summary');
    await page.selectOption('[data-fk=roundingMode]', 'HALF_EVEN');
    await page.selectOption('.enc', 'windows-1252');
    await page.shot('11-wizard');
    await page.click('[data-nav="2"]');
    await page.click('[data-nav="3"]');
    await page.click('#run');
    await page.waitForURL(/#\/job\/\w{8}$/);
    await page.waitForSelector('.reviewbar', {timeout: 20000});
    const jid = page.url().split('/job/')[1];
    const setup = (await api(BASE, `/jobs/${jid}`)).setup.feeds[0].config;
    assert(setup.columns.trade_date.dateFormatsB[0] === 'dd/MM/yyyy', 'per-side date format sent');
    assert(setup.columns.name.valueMap.Bob2 === 'Bob', 'value map sent');
    assert(setup.roundingMode === 'HALF_EVEN' && setup.encoding === 'windows-1252', 'feed options sent');
    assert(/Data quality/.test(await text(page, '.warnbox')), 'overview warns about data quality');
    await page.go(`#/job/${jid}/feed/dq`);
    await page.waitForSelector('#dq');
    const dq = await text(page, '#dq');
    assert(/ERRORS/.test(dq) && /windows-1252/.test(dq), 'verdict and encoding');
    assert(/3, 4/.test(dq), 'duplicate key with line numbers');
    assert(/amount/.test(dq), 'parse errors by column');
    assert(await page.locator('#grid .badge.DUPLICATE').count() === 1, 'duplicate flagged in grid');
    assert(/1 \/ 0/.test(await text(page, '#coltable tr[data-col="amount"]')), 'column parse error count');
    await page.shot('11-data-quality');
  });

  await scenario('12 edit and re-run keeps engine options; excel sheet dropdown hidden for CSV', async open => {
    const jobs = await api(BASE, '/jobs');
    const dqJob = jobs.find(j => j.name === 'E2E data quality');
    assert(dqJob, 'dq job');
    const page = await open();
    await page.go(`#/edit/${dqJob.id}`);
    await page.waitForSelector('tr[data-c="trade_date"]');
    assert(await page.locator('tr[data-c="trade_date"] select[data-k=type]').inputValue() === 'DATE', 'type kept');
    assert(await page.locator('.enc').inputValue() === 'windows-1252', 'encoding kept');
    assert(await page.locator('select.sheet').count() === 0, 'no sheet dropdown for CSV');
  });

  await scenario('13 history newest first, sign-off column, delete (ADMIN), Excel export', async open => {
    const page = await open();
    await page.go('#/history');
    await page.waitForSelector('#hist table');
    const first = await text(page, '#hist tbody tr:first-child');
    assert(/E2E/.test(first), 'newest first: ' + first.slice(0, 80));
    assert(await page.locator('#hist .badge.SO-REJECTED').count() >= 1, 'sign-off state shown');
    const href = `/api/jobs/${job.id}/export?feed=portfolio`;
    const r = await fetch(BASE + href);
    assert(r.ok && /spreadsheet/.test(r.headers.get('content-type') || ''), 'excel export');
    const n = await page.locator('#hist tbody tr').count();
    const id = await page.locator('#hist tbody tr:first-child').getAttribute('data-id');
    await page.click('#hist tbody tr:first-child [data-del]');
    await page.waitForFunction(x => !document.querySelector(`#hist tr[data-id="${x}"]`), id);
    assert(await page.locator('#hist tbody tr').count() === n - 1, 'row removed');
    const g = await api(BASE, '/jobs/' + id, {allowError: true});
    assert(g.status === 404, 'job gone: ' + g.status);
  });
}

module.exports = {run};
