'use strict';
/* End-to-end scenarios against a server with security off (default http://localhost:8081). */
const path = require('path');
const {BASE, CAP_BASE, api, waitJob, assert, scenario} = require('./lib');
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
    await page.locator('#grid tr', {hasText: 'TRD0000134'}).locator('.whybtn').click();
    await page.waitForSelector('h1:has-text("TRD0000134")');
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
    assert(/54 of 58/.test(rb), 'three trades and (via its children) one portfolio explained: ' + rb);
    assert(/Basel portfolio 7 of 8 unexplained/.test(rb), 'portfolio explained via children: ' + rb);
    // root cause (CAUSE) review from the chain
    const sec = page.locator('#why .cause', {has: page.locator('.badge.REFERENCE_CHANGE'), hasText: 'SEC0005: price'});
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
    await page.waitForSelector('#dlg[open] #cfm');
    const msg = await text(page, '#dlg .cfm-msg');
    assert(/rows with differences are still unexplained/.test(msg) && /RWA/.test(msg) && /unexplained in Basel portfolio/.test(msg), 'confirm names rows and amount: ' + msg);
    await page.click('#cfm-no');
    assert(await page.locator('.badge.SO-APPROVED').count() === 0, 'cancel does not approve');
    await page.click('#sof [data-dec=APPROVED]');
    await page.click('#cfm-yes');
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
    assert(await page.locator('#tplf [data-src=securities][data-side=baseline]').count() === 1, 'source pattern per feed');
    await page.fill('#tplf [data-src=securities][data-side=baseline]', '/nas/{date:yyyyMMdd}/securities_a.tsv');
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
    await page.waitForSelector('#toast .err');
    assert(/band/.test(await text(page, '#toast .err')), 'hand rule without a band is refused');
    await page.selectOption('#rm', 'rwa');
    await page.fill('#rmin', '-100000000');
    await page.fill('#rmax', '100000000');
    await page.fill('#rexp', '2099-12-31');
    await page.click('#rulef button[type=submit]');
    await page.waitForSelector('#rules td:has-text("OWN:risk_weight_pct,rwa")');
    assert(/rwa change/.test(await text(page, '#rules tbody tr')) && /expires 2099-12-31/.test(await text(page, '#rules tbody tr')), 'rule shows band and expiry');
    const tpl = await api(BASE, '/templates/' + encodeURIComponent(tplName));
    const secFeed = tpl.setup.feeds.find(f => f.id === 'securities');
    assert(secFeed.baseline === '/nas/{date:yyyyMMdd}/securities_a.tsv', 'path pattern saved: ' + secFeed.baseline);
    // run with a new upload for securities baseline (same file content works) and a run name
    const tA = (await api(BASE, `/jobs/${job.id}`)).feeds.find(f => f.id === 'securities');
    await page.locator('select[data-f=securities][data-s=testrun]').selectOption('upload');
    await page.locator('select[data-f=securities][data-s=baseline]').selectOption('upload');
    const fs = require('fs');
    const tmp = '/tmp/e2e_securities_testrun.tsv';
    const src = await api(BASE, `/jobs/${job.id}/source?feed=securities&key=SEC0005&side=B`);
    assert(src.found, 'source lookup');
    fs.copyFileSync(tA.testrun.location.replace(/^file:/, ''), tmp);
    await page.setInputFiles('input[type=file][data-f=securities][data-s=testrun]', tmp);
    fs.copyFileSync(tA.baseline.location.replace(/^file:/, ''), '/tmp/e2e_securities_baseline.tsv');
    await page.setInputFiles('input[type=file][data-f=securities][data-s=baseline]', '/tmp/e2e_securities_baseline.tsv');
    await page.waitForFunction(() => document.querySelectorAll('.srcpick .better').length >= 2);
    await page.fill('#run-n', 'E2E template run');
    await page.click('#run-go');
    await page.waitForURL(/#\/job\/\w{8}$/);
    await page.waitForSelector('.reviewbar', {timeout: 20000});
    const sub = await text(page, '.pagehead .sub');
    assert(new RegExp('template ' + tplName).test(sub), 'job records template: ' + sub);
    await page.waitForSelector('#why .cause');
    const own = page.locator('#why .cause', {hasText: 'no linked reference change'});
    assert(/all explained/.test(await own.innerText()), 'rule review applied to the 16 risk-weight rows: ' + await own.innerText());
    const tjob = page.url().split('/job/')[1];
    const ruled = await api(BASE, `/jobs/${tjob}/rows`, {method: 'POST', body: {feed: 'trades', tab: 'issues', review: 'EXPECTED', size: 100}});
    assert(ruled.total === 16 && ruled.rows.every(r => r.annotation && r.annotation.ruleId), 'rows reviewed by the rule (within its band): ' + ruled.total);
    await page.shot('08-template-run');
    // save as rule checkbox offered for template runs
    await own.locator('.hd').click();
    await own.locator('[data-ann-driver]').click();
    assert(await page.locator('#ann-rule').count() === 1, 'save-as-rule offered');
    assert(await page.locator('#ann-rule-opts.hide').count() === 1, 'rule options hidden until ticked');
    await page.check('#ann-rule');
    await page.check('#annf input[name=band][value=pct]');
    await page.fill('#band-pct', '5');
    await page.fill('#rule-exp', '2099-06-30');
    await page.check('#annf input[value=EXPECTED]');
    await page.fill('#ann-c', 'Risk weights as reviewed, 5% drift allowed');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('#toast div:has-text("template rule")');
    const rules = await api(BASE, '/templates/' + encodeURIComponent(tplName) + '/rules');
    const fromReview = rules.find(r => r.band && r.band.pct === 5);
    assert(fromReview && fromReview.expires === '2099-06-30' && Object.keys(fromReview.rows || {}).length === 16, 'rule keeps reviewed rows, band and expiry: ' + JSON.stringify(fromReview || rules).slice(0, 300));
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
    await page.waitForSelector(`h1:has-text("${col}")`);
    await page.waitForSelector(`#grid td.key:has-text("${col}")`);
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
    assert(/1 value excluded/.test(await text(page, '#coltable tr[data-col="amount"]')), 'excluded values next to the total');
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
    // the UI downloads through fetch, so the export carries the user name (X-User) like every other request
    await page.evaluate(() => localStorage.setItem('recon.userName', 'Erik Exporter'));
    await page.go(`#/job/${job.id}/feed/portfolio`);
    await page.waitForSelector('a[data-export]');
    const reqP = page.waitForRequest(rq => /\/export/.test(rq.url()));
    const dlP = page.waitForEvent('download');
    await page.click('a[data-export]');
    const rq = await reqP, dl = await dlP;
    assert(rq.headers()['x-user'] === 'Erik Exporter', 'export request names the user: ' + JSON.stringify(rq.headers()));
    assert(/\.xlsx$/.test(dl.suggestedFilename()), 'xlsx download: ' + dl.suggestedFilename());
    await page.go('#/history');
    await page.waitForSelector('#hist table');
    const n = await page.locator('#hist tbody tr').count();
    const id = await page.locator('#hist tbody tr:first-child').getAttribute('data-id');
    await page.click('#hist tbody tr:first-child [data-del]');
    await page.waitForSelector('#dlg[open] #cfm');
    await page.click('#cfm-no');
    assert(await page.locator('#hist tbody tr').count() === n, 'cancel keeps the run');
    await page.click('#hist tbody tr:first-child [data-del]');
    await page.click('#cfm-yes');
    await page.waitForFunction(x => !document.querySelector(`#hist tr[data-id="${x}"]`), id);
    assert(await page.locator('#hist tbody tr').count() === n - 1, 'row removed');
    const g = await api(BASE, '/jobs/' + id, {allowError: true});
    assert(g.status === 404, 'job gone: ' + g.status);
  });

  await scenario('14 attribution: mixed and own changes, unaffected references, gross vs net', async open => {
    const j = await demoJob();
    const page = await open();
    await page.go(`#/job/${j.id}/feed/trades?link=portfolio__trades&dir=down&g=P003`);
    await page.waitForSelector('#fwhy .cause');
    const why = await text(page, '#fwhy');
    assert(/Reference \+ own change/.test(why), 'mixed cause shown: ' + why.slice(0, 300));
    assert(/own change \(risk_weight_pct, rwa\)/.test(why), 'own change names its columns');
    assert(!/COL0021/.test(why), 'COL0021 is not blamed for P003');
    const mixed = page.locator('#fwhy .cause', {hasText: 'Reference + own change'});
    assert(/SEC0005: price 101\.6274 → 93\.4972 \+ own change \(risk_weight_pct\)/.test(await mixed.locator('.lbl').innerText()), 'root change formatted: ' + await mixed.locator('.lbl').innerText());
    await mixed.locator('.hd').click();
    assert(/not split/.test(await text(page, '#fwhy .split-note')), 'split note');
    // shares are of the gross change: never above 100% (and never thousands of % of a near-zero net change); the
    // note appears iff causes push in opposite directions
    const shares = (await page.locator('#fwhy .impact .muted').allInnerTexts()).map(t => +((/([\d.,]+)%/.exec(t) || [])[1] || '0').replace(/,/g, ''));
    assert(shares.every(x => x >= 0 && x <= 100), 'shares within 0..100%: ' + shares);
    const signs = (await page.locator('#fwhy .impact .num').allInnerTexts()).map(t => /▲/.test(t) ? 1 : /▼/.test(t) ? -1 : 0);
    assert((await page.locator('#fwhy .gross-note').count() > 0) === (signs.includes(1) && signs.includes(-1)), 'gross note iff causes offset: ' + signs);
    await page.go(`#/job/${j.id}/row/trades?k=TRD0000133`);
    await page.waitForSelector('.infobox');
    const own = await text(page, '.infobox');
    assert(/own inputs/.test(own) && /COL0021/.test(own) && /not<\/?b?>? ?the cause|not the cause/.test(own.replace(/\s+/g, ' ')), 'unaffected reference explained: ' + own);
    await page.go(`#/job/${j.id}/row/trades?k=TRD0000136`);
    await page.waitForSelector('.infobox');
    assert(/two reasons/.test(await text(page, '.infobox')), 'mixed row headline');
    await page.shot('14-mixed');
  });

  await scenario('15 stale warnings: levels, review a warning, unexplained card filter', async open => {
    const j = await demoJob();
    const page = await open();
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('#stale-stale');
    assert(/COL0021/.test(await text(page, '#stale-stale')), 'own-change collateral is possibly stale');
    assert(!/COL0005/.test(await text(page, '#stale-stale')), 'upstream-driven rows are not in the stale box');
    assert(/COL0005/.test(await text(page, '#stale-check')), 'upstream-driven rows are lower-priority checks');
    await page.go(`#/job/${j.id}/row/collateral?k=COL0021`);
    await page.waitForSelector('[data-ann-warning]');
    await page.click('[data-ann-warning]');
    await page.waitForSelector('#annf');
    assert(/stale-data warning/.test(await text(page, '#dlg h2')), 'warning dialog');
    await page.check('#annf input[value=EXPECTED]');
    await page.fill('#ann-c', 'Haircut change is capped for these trades');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('.warnline:has-text("Warning reviewed")');
    const anns = await api(BASE, `/jobs/${j.id}/annotations?feed=collateral&key=COL0021&type=WARNING`);
    assert((anns.annotations || []).length === 1 && anns.annotations[0].target.driver === 'STALE:trades__collateral', 'WARNING annotation sent: ' + JSON.stringify(anns).slice(0, 200));
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('#stale-dismissed');
    assert(/1 stale-data warning reviewed/.test(await text(page, '#stale-dismissed')), 'dismissed count');
    assert(await page.locator('#stale-stale').count() === 0, 'no open stale warnings left');
    // unexplained card lists exactly the unexplained rows
    await page.go(`#/job/${j.id}/feed/trades`);
    await page.waitForSelector('#card-unexpl');
    const n = +(await page.locator('#card-unexpl .v').innerText()).replace(/\D/g, '');
    await page.click('#card-unexpl');
    await page.waitForURL(/review=unexplained/);
    await page.waitForSelector('#grid .pager');
    assert(new RegExp('\\b' + n + ' rows').test(await text(page, '#grid .pager')), 'grid lists the ' + n + ' unexplained rows: ' + await text(page, '#grid .pager'));
    assert(await page.locator('#f-review').inputValue() === 'unexplained', 'review filter shown');
    await page.shot('15-stale');
  });

  await scenario('16 wizard guesses: business key, decimal comma, dates, price without total', async open => {
    const page = await open();
    await page.go('#/new');
    await page.fill('#r-name', 'E2E european csv');
    await page.setInputFiles('.up-a', path.join(FIX, 'eu_base.csv'));
    await page.waitForSelector('.file.ok .name:has-text("eu_base.csv")');
    await page.setInputFiles('.up-b', path.join(FIX, 'eu_test.csv'));
    await page.waitForSelector('.file.ok .name:has-text("eu_test.csv")');
    const g = await text(page, '.guesses');
    assert(/key account \+ isin/.test(g) && /lot_id looks like a technical row id/.test(g), 'business key, not lot_id: ' + g);
    assert(/decimal comma detected/.test(g), 'decimal comma: ' + g);
    assert(/share a key/.test(g), 'non-unique key hint');
    assert(/trade_date: date/.test(g), 'date detected');
    assert(await page.locator('tr[data-c="lot_id"] input[data-k=key]').isChecked() === false, 'lot_id not key');
    assert(await page.locator('tr[data-c="trade_date"] select[data-k=type]').inputValue() === 'DATE', 'trade_date DATE');
    assert(await page.locator('tr[data-c="price"] select[data-k=type]').inputValue() === 'NUMERIC', 'price numeric');
    await page.check('.dups');
    assert(await page.locator('tr[data-c="price"] select[data-k=aggregate]').inputValue() === 'AVG', 'price averaged when consolidating');
    await page.click('[data-nav="2"]');
    await page.click('[data-nav="3"]');
    await page.click('#run');
    await page.waitForURL(/#\/job\/\w{8}$/);
    await page.waitForSelector('.reviewbar', {timeout: 20000});
    const jid = page.url().split('/job/')[1];
    const jj = await api(BASE, `/jobs/${jid}`);
    const cfg = jj.setup.feeds[0].config;
    assert(cfg.decimalSeparator === ',' && cfg.columns.price.rollup === 'NONE', 'setup sent: ' + JSON.stringify(cfg).slice(0, 200));
    const sum = jj.feeds[0].summary;
    const price = sum.columns.find(c => c.column === 'price');
    assert(price.totalA == null, 'price has no total, so it is never the headline measure');
    assert(sum.dataQuality.parseErrorsA === 0 && sum.dataQuality.parseErrorsB === 0, 'every value parsed: ' + JSON.stringify(sum.dataQuality).slice(0, 200));
    const mv = sum.columns.find(c => c.column === 'market_value');
    assert(+mv.totalDiff === 1825, 'market value change with decimal comma: ' + mv.totalDiff);
  });

  await scenario('17 schema change: a column missing from the test run is a banner, a tile and a reviewable issue', async open => {
    const fs = require('fs');
    const src = path.join(__dirname, '../../main/resources/demo/trades_baseline.txt');
    const lines = fs.readFileSync(src, 'utf8').split(/\r?\n/).filter(Boolean);
    const rwa = lines[0].split('|').indexOf('rwa');
    const norwa = lines.map(l => l.split('|').filter((_, i) => i !== rwa).join('|')).join('\n') + '\n';
    const up = async (name, text) => {
      const fd = new FormData();
      fd.append('file', new Blob([text]), name);
      const r = await fetch(BASE + '/api/uploads', {method: 'POST', body: fd});
      assert(r.ok, 'upload ' + name + ': ' + r.status);
      return (await r.json()).uploadId;
    };
    const a = await up('trades_baseline.txt', fs.readFileSync(src, 'utf8')), b = await up('trades_norwa.txt', norwa);
    const started = await api(BASE, '/jobs', {method: 'POST', body: {name: 'E2E schema change', feeds: [{id: 'trades', baseline: a, testrun: b,
      config: {name: 'basel_trades', delimiter: '|', keyColumns: ['trade_id'], ignoreColumns: ['load_ts'], columns: {rwa: {type: 'NUMERIC'}, ead: {type: 'NUMERIC'}}}}], links: []}});
    const j = await waitJob(BASE, started.id);
    assert(j.status === 'DONE', 'job done: ' + j.status);
    const page = await open();
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('.schema-banner');
    const banner = await text(page, '.schema-banner');
    assert(/missing from the test run/.test(banner) && /rwa/.test(banner), 'banner names the column: ' + banner);
    const tile = await text(page, '.kpi-missing');
    assert(/RWA/.test(tile) && /missing in test run/.test(tile), 'headline tile says missing: ' + tile);
    const rb = await text(page, '.reviewbar');
    assert(!/No differences to review/.test(rb) && /1 schema change/.test(rb), 'review bar counts the schema change: ' + rb);
    assert(/ERRORS/.test(await text(page, '.warnbox[role=alert]:not(.schema-banner)')), 'data quality ERRORS');
    await page.shot('17-schema-banner');
    // accept the intended schema change
    await page.click('.schema-banner [data-ann-schema="rwa"]');
    await page.check('#annf input[value=EXPECTED]');
    await page.fill('#ann-c', 'rwa moved to the capital feed in R26.12');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('.schema-banner .ann-EXPECTED');
    const rv = await api(BASE, `/jobs/${j.id}/review`);
    assert(rv.unexplained === 0 && rv.schemaIssues === 1, 'schema change reviewed: ' + JSON.stringify(rv).slice(0, 200));
    // dataset page shows the banner too
    await page.go(`#/job/${j.id}/feed/trades`);
    await page.waitForSelector('.schema-banner .ann-EXPECTED');
  });

  await scenario('18 rows not kept (detail cap): notice, exact counts, review all keeps them unexplained, approve warns', async open => {
    const started = await api(CAP_BASE, '/demo', {method: 'POST', headers: {'X-User': 'carl'}});
    const j = await waitJob(CAP_BASE, started.id);
    assert(j.status === 'DONE', 'capped demo done: ' + j.status);
    const rv0 = await api(CAP_BASE, `/jobs/${j.id}/review`);
    assert(rv0.rowsWithIssues === 58 && rv0.unexplained === 58 && rv0.rowsNotKept > 0, 'exact counts with rows not kept: ' + JSON.stringify(rv0).slice(0, 300));
    const page = await open({base: CAP_BASE});
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('#notkept');
    const nk = await text(page, '#notkept');
    assert(/rows with issues are not kept for row-level review \(memory cap\); counts and totals are exact/.test(nk), 'overview notice: ' + nk);
    assert(/detail-memory-fraction/.test(nk) && /FAIL_TRUNCATED/.test(nk), 'notice gives guidance: ' + nk);
    assert(/58 of 58 rows with differences still unexplained/.test(await text(page, '.reviewbar')), 'review bar uses exact counts');
    // the hero amount is the exact total change while nothing is reviewed
    const hero = await text(page, '#head-unexpl');
    assert(/not kept for review/.test(hero), 'hero says part of the amount is in rows not kept: ' + hero);
    await page.shot('18-not-kept-overview');
    // review every kept trade in the view: the rows not kept stay unexplained
    await page.go(`#/job/${j.id}/feed/trades?tab=issues`);
    await page.waitForSelector('#notkept');
    await page.waitForSelector('#bulk-all');
    assert(/not in this list/.test(await text(page, '#bulk-notkept')), 'bulk bar warns about rows not kept');
    await page.click('#bulk-all');
    await page.check('#annf input[value=EXPECTED]');
    await page.fill('#ann-c', 'checked');
    await page.click('#annf button[type=submit]');
    await page.waitForFunction(() => !document.querySelector('#dlg').open);
    await page.waitForSelector('#grid .ann-EXPECTED');
    const tr = (await api(CAP_BASE, `/jobs/${j.id}/review`)).feeds.trades;
    assert(tr.unexplained === tr.rowsNotKept && tr.unexplained > 0, 'kept rows reviewed, rows not kept unexplained: ' + JSON.stringify(tr).slice(0, 300));
    await page.go(`#/job/${j.id}`);
    await page.waitForSelector('#sof');
    await page.click('#sof [data-dec=APPROVED]');
    await page.waitForSelector('#dlg[open] #so-notkept');
    assert(/not kept for row-level review/.test(await text(page, '#so-notkept')), 'approve dialog warns');
    await page.click('#cfm-no');
  });

  await scenario('19 wide grid: key column stays visible when scrolling sideways; changed columns per row; sortable columns table', async open => {
    const page = await open();
    await page.setViewportSize({width: 900, height: 900});
    await page.go(`#/job/${job.id}/feed/trades?tab=issues&cols=all`);
    await page.waitForSelector('#grid table.grid td.key');
    assert(/Changed columns/.test(await text(page, '#grid thead')), 'changed columns header');
    assert(await page.locator('#grid td.changedcols .chip').count() > 0, 'changed columns listed per row');
    const pos = await page.$eval('#grid td.key', td => getComputedStyle(td).position);
    assert(pos === 'sticky', 'key cell is sticky: ' + pos);
    const before = await page.$eval('#grid td.key', td => td.getBoundingClientRect().left);
    await page.$eval('#grid .tablewrap', w => { w.scrollLeft = 600; });
    await page.waitForTimeout(100);
    const scrolled = await page.$eval('#grid .tablewrap', w => w.scrollLeft);
    const after = await page.$eval('#grid td.key', td => td.getBoundingClientRect().left);
    assert(scrolled > 0 && Math.abs(after - before) < 2, `key column stays put (scrolled ${scrolled}, ${before} -> ${after})`);
    // columns table: click "Rows differing" to sort by mismatches, largest first
    await page.click('#coltable th[data-csort=mismatches]');
    const counts = (await page.locator('#coltable tbody tr td:nth-child(3)').allInnerTexts()).map(t => +t.replace(/\D/g, ''));
    assert(counts.every((c, i) => i === 0 || counts[i - 1] >= c), 'sorted by rows differing: ' + counts);
    await page.shot('19-sticky-key');
  });
}

module.exports = {run};
