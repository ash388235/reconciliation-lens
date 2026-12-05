'use strict';
/*
 * Scenarios against a server with recon.security.mode=basic and recon.signoff.four-eyes=true
 * (default http://localhost:8086) and users ana (ANALYST), apu (APPROVER), vic (VIEWER), adm (ADMIN), password "pw".
 */
const {SEC_BASE, api, waitJob, assert, scenario} = require('./lib');

async function run() {
  let jobId;
  await scenario('S1 viewer: read-only (no run, no review, no sign-off)', async open => {
    jobId = (await waitJob(SEC_BASE, (await api(SEC_BASE, '/demo', {method: 'POST', user: 'adm'})).id, {user: 'adm'})).id;
    const page = await open({base: SEC_BASE, user: 'vic'});
    await page.go(`#/job/${jobId}`);
    await page.waitForSelector('#why .cause .bd:not(.hide)');
    assert(/vic/.test(await page.innerText('#user-name')) && /viewer/.test(await page.innerText('#user-roles')), 'user and roles shown');
    assert(!(await page.isVisible('#btn-demo')), 'Run demo hidden');
    assert(!(await page.isVisible('#nav-new')), 'New reconciliation hidden');
    assert(await page.locator('#why [data-ann-driver]').isDisabled(), 'review disabled');
    assert(/APPROVER role/.test(await page.innerText('#sopanel')), 'sign-off explains missing role');
    assert(await page.locator('#savetpl').count() === 0, 'no save-as-template');
    const r = await api(SEC_BASE, `/jobs/${jobId}/annotations`, {method: 'POST', user: 'vic', body: {type: 'FEED', feed: 'trades', status: 'OPEN'}, allowError: true});
    assert(r.status === 403, 'server 403 for viewer');
    await page.shot('S1-viewer');
  });

  await scenario('S2 analyst reviews a cause', async open => {
    const page = await open({base: SEC_BASE, user: 'ana'});
    await page.go(`#/job/${jobId}`);
    await page.waitForSelector('#why .cause .bd:not(.hide) [data-ann-driver]');
    await page.click('#why .cause .bd [data-ann-driver]');
    await page.fill('#ann-c', 'Expected eligibility change');
    await page.click('#annf button[type=submit]');
    await page.waitForSelector('#why .cause .ann-EXPECTED');
    const ev = await api(SEC_BASE, `/jobs/${jobId}/annotations`, {user: 'ana'});
    assert(ev.annotations[0].author === 'ana', 'author from login');
    assert(await page.locator('#sof').count() === 0 || !(await page.isVisible('#sof')), 'analyst cannot sign off');
  });

  await scenario('S3 four-eyes: the admin who ran it cannot approve; approver approves and the run locks', async open => {
    const page = await open({base: SEC_BASE, user: 'adm'});
    await page.go(`#/job/${jobId}`);
    await page.waitForSelector('#sopanel .badge');
    const so = await page.innerText('#sopanel');
    assert(/cannot sign off|four-eyes|ran it/i.test(so), 'four-eyes reason shown: ' + so.slice(0, 200));
    const r = await api(SEC_BASE, `/jobs/${jobId}/signoff`, {method: 'POST', user: 'adm', body: {decision: 'APPROVED', comment: 'self'}, allowError: true});
    assert(r.status === 403, 'self-approval refused: ' + r.status);
    await page.shot('S3-four-eyes');
    const p2 = await open({base: SEC_BASE, user: 'apu'});
    await p2.go(`#/job/${jobId}`);
    await p2.waitForSelector('#sof [data-dec=APPROVED]');
    await p2.fill('#so-c', 'Reviewed with the analyst');
    await p2.click('#sof [data-dec=APPROVED]');
    await p2.waitForSelector('#dlg[open] #cfm');   // unexplained rows: app dialog, not the browser's confirm()
    await p2.click('#cfm-yes');
    await p2.waitForSelector('.reviewbar .badge.SO-APPROVED');
    await p2.shot('S3-approved');
  });

  await scenario('S4 locked run: analyst can no longer review', async open => {
    const page = await open({base: SEC_BASE, user: 'ana'});
    await page.go(`#/job/${jobId}`);
    await page.waitForSelector('#why .cause .bd:not(.hide) [data-ann-driver]');
    assert(await page.locator('#why [data-ann-driver]').isDisabled(), 'disabled when locked');
    assert(/locked/i.test(await page.getAttribute('#why [data-ann-driver]', 'title')), 'tooltip explains');
    await page.go(`#/job/${jobId}/feed/trades`);
    await page.waitForSelector('#grid table');
    assert(await page.locator('#grid input[data-selk]').count() === 0, 'no row selection when locked');
  });

  await scenario('S5 not signed in: sign-in message, API answers 401', async open => {
    const r = await api(SEC_BASE, '/jobs', {allowError: true});
    assert(r.status === 401 && /Basic/.test(r.headers.get('www-authenticate') || ''), '401 with challenge');
    // wrong password: the browser's login attempt fails, so the app must say that sign-in is needed
    const page = await open({base: SEC_BASE, user: 'nobody', password: 'wrong'});
    await page.goto(SEC_BASE + '/#/history');
    await page.waitForSelector('#authbar:not(.hide)', {timeout: 10000});
    assert(/Sign-in needed/.test(await page.innerText('#authbar')), 'sign-in bar');
    assert(/Not signed in/.test(await page.innerText('#user-name')), 'header says not signed in');
    page.errors = page.errors.filter(e => !/401|Unauthorized/i.test(e));
  });
}

module.exports = {run};
