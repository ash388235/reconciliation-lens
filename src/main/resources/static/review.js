'use strict';
/*
 * Review and sign-off: annotation badges and dialogs (row, root cause, driver, feed; single and bulk), annotation
 * history, the job sign-off panel (approve / reject, four-eyes, lock) and "save as rule" for template runs.
 * Uses helpers from app.js (api, postJson, esc, openDialog, ME, can, ...).
 */

const SIGNOFF = {};          // jobId -> GET /signoff answer
const ANN_STATUSES = [
  ['EXPECTED', 'Expected', 'The change was intended (e.g. a methodology or data change in this release).'],
  ['EXPLAINED', 'Explained', 'Not intended, but understood and acceptable.'],
  ['DEFECT', 'Defect', 'Wrong: the test run has a bug. Usually with a ticket.'],
  ['OPEN', 'Open', 'Being investigated. Comment optional.']];
const ANN_TXT = Object.fromEntries(ANN_STATUSES.map(([k, l]) => [k, l]));
const VIA_TXT = {ROW: 'on this row', DRIVER: 'on its cause', CAUSE: 'on its root cause', FEED: 'on the whole dataset',
  CHILDREN: 'via its explained child rows', WARNING: 'on this warning', SCHEMA: 'on this schema change'};

function invalidateJob(id) { delete JOBS[id]; delete SIGNOFF[id]; }

async function loadSignoff(job, force) {
  if (!force && SIGNOFF[job.id]) return SIGNOFF[job.id];
  try { SIGNOFF[job.id] = await api(`/jobs/${job.id}/signoff`); }
  catch { SIGNOFF[job.id] = {state: (job.review && job.review.signoff && job.review.signoff.state) || 'PENDING', history: [], locked: false}; }
  return SIGNOFF[job.id];
}
const jobLocked = job => !!(SIGNOFF[job.id] && SIGNOFF[job.id].locked);
/** Attributes for an annotate button: disabled when the role is missing or the job is approved (locked). */
function annDisabled(job) {
  if (!can('ANALYST')) return `disabled title="Reviewing needs the ANALYST role (you are ${esc(ME.user)})" aria-disabled="true"`;
  if (jobLocked(job)) return 'disabled title="This reconciliation is approved and locked. An approver must reject it before it can be reviewed again." aria-disabled="true"';
  return '';
}

/** Small coloured badge for an effective annotation ({status, via, comment, ticket, author, at, ruleId}). */
function annBadge(a) {
  if (!a || !a.status) return '';
  const tip = `${ANN_TXT[a.status] || a.status} ${VIA_TXT[a.via] || ''}${a.comment ? ': ' + a.comment : ''}${a.ticket ? ' [' + a.ticket + ']' : ''} (${a.author || ''}${a.at ? ', ' + fmtTime(a.at) : ''})${a.ruleId ? ' · from template rule' : ''}`;
  return `<span class="ann ann-${esc(a.status)}" title="${esc(tip)}">${esc(ANN_TXT[a.status] || a.status)}${a.via && a.via !== 'ROW' ? `<span class="via"> · ${esc(String(a.via).toLowerCase())}</span>` : ''}${a.ruleId ? '<span class="via"> · rule</span>' : ''}</span>`;
}
function annText(a) {
  if (!a) return '';
  return `<span class="small">${a.comment ? `“${esc(a.comment)}”` : ''}${a.ticket ? ` <span class="chip">${esc(a.ticket)}</span>` : ''}
    <span class="muted">${esc(VIA_TXT[a.via] || '')} · ${esc(a.author || '')}${a.at ? ', ' + esc(fmtTime(a.at)) : ''}${a.ruleId ? ' · applied by a template rule' : ''}</span></span>`;
}

/** Wires [data-ann-driver], [data-ann-cause] buttons inside el. */
function bindAnnButtons(el, job, onDone) {
  $$('[data-ann-driver]', el).forEach(b => b.onclick = e => {
    e.stopPropagation();
    annotateDialog(job, {type: 'DRIVER', feed: b.dataset.annFeed, driver: b.dataset.annDriver, label: 'cause “' + b.dataset.annLabel + '”'}, onDone);
  });
  $$('[data-ann-warning]', el).forEach(b => b.onclick = e => {
    e.stopPropagation();
    annotateDialog(job, {type: 'WARNING', feed: b.dataset.annFeed, key: b.dataset.annKey, driver: b.dataset.annWarning, label: 'stale-data warning on ' + b.dataset.annLabel}, onDone);
  });
  $$('[data-ann-schema]', el).forEach(b => b.onclick = e => {
    e.stopPropagation();
    annotateDialog(job, {type: 'SCHEMA', feed: b.dataset.annFeed, key: b.dataset.annSchema, label: 'schema change: ' + b.dataset.annLabel}, onDone);
  });
  $$('[data-ann-cause]', el).forEach(b => b.onclick = e => {
    e.stopPropagation();
    annotateDialog(job, {type: 'CAUSE', feed: b.dataset.annCause, key: b.dataset.annKey, label: 'root cause ' + b.dataset.annLabel}, onDone);
  });
}

const TYPE_HELP = {
  ROW: 'Applies to this row only.',
  DRIVER: 'Applies to every row this cause explains (now and, as a rule, in future runs of the template).',
  CAUSE: 'Applies to every row whose root causes are all reviewed, wherever the change travelled.',
  FEED: 'Fallback for every row of this dataset that has no more specific review, including rows with differences that were not kept for row-level review (memory cap): this is the only review that covers those.',
  SCHEMA: 'Applies to this column missing from (or new in) the test run. Expected / Explained accept the schema change; as a rule, later runs with the same change are accepted too.',
  WARNING: 'Dismisses (Expected / Explained) or confirms (Defect / Open) this stale-data warning only. It does not change the review of the row\'s own difference.'};

/**
 * Review dialog. target: {type: ROW|CAUSE|DRIVER|FEED, feed, key?, keys?, driver?, label}.
 * Status EXPECTED / EXPLAINED / DEFECT / OPEN, comment (required unless OPEN), ticket, optional "save as rule".
 */
function annotateDialog(job, target, onDone) {
  if (!can('ANALYST')) { toast('Reviewing needs the ANALYST role.', true); return; }
  if (jobLocked(job)) { toast('This reconciliation is approved and locked.', true); return; }
  const ruleOk = !!job.template && (can('APPROVER') || can('ADMIN')) && target.type !== 'FEED';
  const n = target.keys ? target.keys.length : 1;
  openDialog(`<form id="annf" novalidate><h2 id="dlg-title">Review ${esc(target.label)}</h2>
    <p class="small muted">${esc(TYPE_HELP[target.type] || '')}${target.keys ? ` One annotation per row (${fmtInt(n)}).` : ''} Nothing is overwritten: a new review supersedes the previous one and the history is kept.</p>
    <fieldset class="statuses"><legend>Status</legend>
      ${ANN_STATUSES.map(([k, l, h], i) => `<label class="st st-${k}"><input type="radio" name="st" value="${k}" ${i === 0 ? 'checked' : ''}> <b>${l}</b><span class="small muted">${esc(h)}</span></label>`).join('')}
    </fieldset>
    <label class="f req"><span>Comment</span><textarea id="ann-c" rows="3" maxlength="2000" placeholder="Why is this expected / what is wrong?"></textarea></label>
    <div class="err small" id="ann-err" role="alert"></div>
    <label class="f"><span>Ticket (optional)</span><input type="text" id="ann-t" maxlength="100" placeholder="e.g. JIRA-1234"></label>
    ${ruleOk ? `<label class="small" style="display:block;margin-top:8px"><input type="checkbox" id="ann-rule"> Also save as a rule on template <b>${esc(job.template)}</b>
      <span class="muted">(future runs get this review only for the same difference)</span></label>
      <div id="ann-rule-opts" class="hide rule-opts">
        <p class="small muted">The rule stores the reviewed A and B values of ${target.keys ? 'these ' + plural(n, 'row') : target.type === 'ROW' || target.type === 'WARNING' ? 'this row' : target.type === 'SCHEMA' ? 'this schema change' : 'every row it covers now'}.
          A future run gets the status only where the difference is the same; otherwise the row is marked Open with “rule matched but the difference changed”.</p>
        <fieldset class="row" style="margin:4px 0"><legend class="small">Allowed drift of the difference</legend>
          <label class="small"><input type="radio" name="band" value="exact" checked> exactly the reviewed values</label>
          <label class="small"><input type="radio" name="band" value="abs"> within ± <input type="number" id="band-abs" min="0" step="any" size="8" aria-label="Absolute tolerance"></label>
          <label class="small"><input type="radio" name="band" value="pct"> within ± <input type="number" id="band-pct" min="0" step="any" size="5" aria-label="Percent tolerance"> %</label></fieldset>
        <label class="f small"><span>Expires (optional)</span><input type="date" id="rule-exp"></label></div>` : ''}
    <div class="dlg-actions"><button type="button" class="btn ghost" data-close>Cancel</button><button type="submit" class="btn" id="ann-ok">Save review</button></div></form>`, 'wide');
  const c = $('#ann-c'), lab = $('#annf .f.req');
  const sync = () => { const open = $('#annf input[name=st]:checked').value === 'OPEN'; lab.classList.toggle('req', !open); c.placeholder = open ? 'Optional for OPEN' : 'Why is this expected / what is wrong?'; };
  $$('#annf input[name=st]').forEach(r => r.onchange = sync);
  if ($('#ann-rule')) $('#ann-rule').onchange = () => $('#ann-rule-opts').classList.toggle('hide', !$('#ann-rule').checked);
  c.focus();
  $('#annf').onsubmit = async e => {
    e.preventDefault();
    const status = $('#annf input[name=st]:checked').value;
    const comment = c.value.trim();
    if (!comment && status !== 'OPEN') { $('#ann-err').textContent = 'A comment is required (except for OPEN).'; c.classList.add('invalid'); c.focus(); return; }
    const body = {type: target.type, feed: target.feed, status, comment, ticket: $('#ann-t').value.trim() || null};
    if (target.keys) body.keys = target.keys; else if (target.key != null) body.key = target.key;
    if (target.driver) body.driver = target.driver;
    if ($('#ann-rule') && $('#ann-rule').checked) {
      body.saveAsRule = true; body.template = job.template;
      const bm = $('#annf input[name=band]:checked').value;
      const bv = bm === 'abs' ? +$('#band-abs').value : bm === 'pct' ? +$('#band-pct').value : null;
      if (bm !== 'exact' && !(bv > 0)) { $('#ann-err').textContent = 'Enter the allowed drift (a positive number) or choose “exactly”.'; return; }
      if (bm === 'abs') body.band = {abs: bv}; else if (bm === 'pct') body.band = {pct: bv};
      if ($('#rule-exp').value) body.expires = $('#rule-exp').value;
    }
    $('#ann-ok').disabled = true;
    try {
      const res = await postJson(`/jobs/${job.id}/annotations`, body);
      closeDialog();
      toast(`Saved ${plural((res.annotations || []).length || n, 'review')}${body.saveAsRule ? ' and the template rule' : ''}. ${res.review ? fmtInt(res.review.unexplained) + ' rows still unexplained.' : ''}`);
      if (onDone) onDone(res);
    } catch (err) { $('#ann-err').textContent = err.message; $('#ann-ok').disabled = false; }
  };
}

/** History of the annotations on one target (newest first). */
async function annotationHistory(job, t) {
  try {
    const r = await api(`/jobs/${job.id}/annotations` + qs({feed: t.feed, key: t.key, type: t.type}));
    openDialog(`<h2 id="dlg-title">Review history: ${esc(t.label)}</h2>
      ${(r.annotations || []).length ? `<table><thead><tr><th>When</th><th>Who</th><th>Status</th><th>Comment</th><th>Ticket</th></tr></thead><tbody>
      ${r.annotations.map(a => `<tr><td class="nowrap small">${esc(fmtTime(a.at))}</td><td>${esc(a.author)}</td><td>${annBadge({...a, via: a.target && a.target.type})}</td>
        <td class="wrap">${esc(a.comment || '')}</td><td>${esc(a.ticket || '')}</td></tr>`).join('')}</tbody></table>` : '<p class="muted">No reviews on this row itself (its status may come from its cause, root cause or the dataset).</p>'}
      <div class="dlg-actions"><button type="button" class="btn" data-close>Close</button></div>`, 'wide');
  } catch (e) { toast(e.message, true); }
}

// ---------------------------------------------------------------- sign-off
function signoffBadge(so, big) {
  const st = (so && so.state) || 'PENDING';
  const txt = {PENDING: 'not signed off', APPROVED: 'approved', REJECTED: 'rejected'}[st] || st;
  return `<span class="badge SO-${esc(st)} ${big ? 'big' : ''}" title="Sign-off: ${esc(txt)}${so && so.current ? ' by ' + esc(so.current.author) + ', ' + esc(fmtTime(so.current.at)) : ''}">${st === 'APPROVED' ? '🔒 ' : ''}${esc(txt)}</span>`;
}

/** "rwa +1.2M unexplained in Portfolio" for the top dataset's headline measure (empty when unknown). */
function signoffUnexplainedText(job) {
  try {
    const top = topFeeds(job)[0], sum = (top && top.summary) || {}, ud = (sum.review && sum.review.unexplainedDeltas) || {};
    const headM = (sum.columns || []).filter(c => c.numeric && c.totalDiff != null).sort((a, b) => measureRank(a.column) - measureRank(b.column))[0];
    if (!headM || ud[headM.column] == null) return '';
    return `${mName(headM.column)} ${fmtD(ud[headM.column])} of ${fmtD(headM.totalDiff)} unexplained in ${feedName(job, top.id)}`;
  } catch { return ''; }
}

async function signoffPanel(el, job) {
  const so = await loadSignoff(job, true);
  const rv = job.review || {};
  const cur = so.current;
  const reason = !can('APPROVER') ? `Signing off needs the APPROVER role (you are ${ME.user}).` : (so.canSignOff === false ? (so.reason || 'You cannot sign off this reconciliation.') : '');
  el.innerHTML = `
    <div class="row center" style="margin-bottom:6px">${signoffBadge(so, true)}
      ${cur ? `<span class="small">by <b>${esc(cur.author)}</b>, ${esc(fmtTime(cur.at))}${cur.comment ? ` — “${esc(cur.comment)}”` : ''}</span>` : '<span class="small muted">Nobody has signed this off yet.</span>'}</div>
    <p class="small">${rv.unexplained ? `<b class="warnc">${+rv.schemaUnexplained ? plural(rv.unexplained, 'issue') : plural(rv.unexplained, 'row') + ' with differences'} still unexplained</b> of ${fmtInt(rv.rowsWithIssues)}${+rv.defects ? `, <b class="worse">${plural(+rv.defects, 'reviewed as Defect', 'reviewed as Defect')}</b>` : ''}${+rv.schemaUnexplained ? `, incl. ${plural(+rv.schemaUnexplained, 'schema change')}` : ''}.` : rv.rowsWithIssues ? `<b class="better">Every difference is reviewed as expected or explained.</b>` : '<b class="better">No differences.</b>'}
      ${+rv.rowsNotKept ? `<b class="warnc">${fmtInt(+rv.rowsNotKept)} of them not kept for row-level review (memory cap).</b>` : ''}
      Run by <b>${esc(so.runBy || job.runBy || 'unknown')}</b>.${so.fourEyes ? ' Four-eyes: the person who ran it cannot sign it off.' : ''}</p>
    ${so.locked ? '<div class="infobox small">🔒 Approved and locked: reviews cannot be added or changed. An approver can reject it to reopen the review.</div>' : ''}
    ${reason ? `<div class="small muted" id="so-reason">${esc(reason)}</div>` : ''}
    <form id="sof" class="${reason ? 'hide' : ''}">
      <label class="f"><span>Comment <span class="muted">(required to reject)</span></span><textarea id="so-c" rows="2" maxlength="2000" placeholder="${rv.unexplained ? 'e.g. remaining differences accepted because …' : 'optional'}"></textarea></label>
      <div class="err small" id="so-err" role="alert"></div>
      <div class="row" style="margin:6px 0 0">
        ${so.state !== 'APPROVED' ? `<button type="button" class="btn approve" data-dec="APPROVED">Approve and lock</button>` : ''}
        <button type="button" class="btn danger" data-dec="REJECTED">${so.state === 'APPROVED' ? 'Reject (unlock)' : 'Reject'}</button></div>
    </form>
    ${(so.history || []).length ? `<details style="margin-top:8px"><summary class="small">Sign-off history (${so.history.length})</summary><table class="small"><tbody>
      ${so.history.map(h => `<tr><td class="nowrap">${esc(fmtTime(h.at))}</td><td>${esc(h.author)}</td><td>${signoffBadge({state: h.decision})}</td><td class="wrap">${esc(h.comment || '')}</td></tr>`).join('')}</tbody></table></details>` : ''}`;
  $$('[data-dec]', el).forEach(b => b.onclick = async () => {
    const decision = b.dataset.dec, comment = $('#so-c', el).value.trim();
    if (decision === 'REJECTED' && !comment) { $('#so-err', el).textContent = 'Give a reason to reject.'; $('#so-c', el).focus(); return; }
    const nk = +rv.rowsNotKept || 0, nkUn = +rv.notKeptUnexplained || 0;
    if (decision === 'APPROVED' && (rv.unexplained || nk)) {
      const ud = signoffUnexplainedText(job);
      const dft = +rv.defects || 0, sch = +rv.schemaUnexplained || 0;
      const nkTxt = nk ? `<p class="small warnc" id="so-notkept"><b>${fmtInt(nk)} ${nk === 1 ? 'row' : 'rows'} with differences ${nk === 1 ? 'was' : 'were'} not kept for row-level review (memory cap)</b>: nobody could look at ${nk === 1 ? 'it' : 'them'} row by row. `
        + (nkUn ? `${nkUn === 1 ? 'It counts' : 'They count'} as unexplained above.` : 'They are covered only by the review of the whole dataset.') + '</p>' : '';
      const ok = await appConfirm(rv.unexplained ? `${sch ? plural(rv.unexplained, 'issue') : plural(rv.unexplained, 'row with differences', 'rows with differences')} ${rv.unexplained === 1 ? 'is' : 'are'} still unexplained${ud ? ' (' + ud + ')' : ''}`
        + `${dft ? `, of which ${dft} ${dft === 1 ? 'is' : 'are'} reviewed as DEFECT` : ''}${sch ? `${dft ? ' and' : ', of which'} ${plural(sch, 'is a schema change', 'are schema changes')}` : ''}${nkUn ? `${dft || sch ? ' and' : ', of which'} ${fmtInt(nkUn)} ${nkUn === 1 ? 'was' : 'were'} not kept for review` : ''}. Approve and lock anyway?`
        : `Every kept difference is reviewed, but ${fmtInt(nk)} ${nk === 1 ? 'row was' : 'rows were'} not kept for row-level review. Approve and lock anyway?`,
        {title: rv.unexplained ? 'Approve with unexplained differences' : 'Approve with rows not kept for review', okText: 'Approve and lock',
          html: nkTxt + '<p class="small muted">Your comment is recorded with the sign-off. Locking stops further reviews until an approver rejects it.</p>'});
      if (!ok) return;
    }
    b.disabled = true;
    try {
      await postJson(`/jobs/${job.id}/signoff`, {decision, comment});
      toast(decision === 'APPROVED' ? 'Approved: the reconciliation is locked.' : 'Rejected.');
      invalidateJob(job.id); route();
    } catch (e) { $('#so-err', el).textContent = e.message; b.disabled = false; }
  });
}

// ---------------------------------------------------------------- misc
// Excel exports go through fetch so they carry the same user header as every other request (security off: X-User).
document.addEventListener('click', async e => {
  const a = e.target.closest('a[data-export]');
  if (!a || e.ctrlKey || e.metaKey || e.shiftKey) return;
  e.preventDefault();
  if (a.dataset.busy) return;
  a.dataset.busy = '1';
  const t = toast('Preparing the Excel file…');
  try { const n = await downloadApi(a.dataset.export, 'reconciliation.xlsx'); t.remove(); toast('Downloaded ' + n); }
  catch (err) { t.remove(); toast('Export failed: ' + err.message, true); }
  finally { delete a.dataset.busy; }
});
document.addEventListener('click', e => {
  const b = e.target.closest('[data-copy]');
  if (!b) return;
  e.preventDefault();
  const v = b.dataset.copy;
  (navigator.clipboard ? navigator.clipboard.writeText(v) : Promise.reject()).then(() => toast('Copied')).catch(() => { window.prompt('Copy:', v); });
});
