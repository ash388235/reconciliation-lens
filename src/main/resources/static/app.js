'use strict';
/*
 * Reconcile UI: plain JS, no build step, no external dependencies. Talks to /api (see ApiController).
 *
 * Screens (URL hash):
 *   #/history                         list of reconciliations
 *   #/new, #/edit/{job}               setup wizard (feeds -> links -> review & run)
 *   #/feeds                           saved feed definitions
 *   #/job/{job}                       results overview: lineage, KPIs, what changed and why, stale-data checks
 *   #/job/{job}/feed/{feed}?...       one feed, whole or scoped through a link (link, dir, g = group values)
 *   #/job/{job}/row/{feed}?k=rawKey   one row: what changed and why (root-cause chains, measure reconciliation, used by)
 *   #/job/{job}/impact/{feed}         impact of a reference feed's changes on the rows that use it
 * Every results URL may carry t=<trail>: the drill path that led there, shown as breadcrumbs.
 */

const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const esc = v => v == null ? '' : String(v).replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
const app = $('#app');
const SEP = '\u001f';
const LOCALE = 'en-US';

// ---------------------------------------------------------------- formatting
const isNum = v => v != null && v !== '' && isFinite(+v);
function fmtN(v, maxDp = 4) {
  if (v == null || v === '') return '';
  if (!isNum(v)) return String(v);
  return (+v).toLocaleString(LOCALE, {maximumFractionDigits: maxDp});
}
function fmtInt(v) { return v == null ? '' : (+v).toLocaleString(LOCALE); }
/** Signed delta with thousands separators. */
function fmtD(v) {
  if (v == null || v === '' || !isNum(v)) return v == null ? '' : String(v);
  const n = +v, a = Math.abs(n);
  const s = a.toLocaleString(LOCALE, {maximumFractionDigits: a >= 100 ? 2 : 4});
  return (n > 0 ? '+' : n < 0 ? '−' : '') + s;
}
/** Compact signed/unsigned number: 4.44M. Full value goes in a title. */
function fmtC(v, signed) {
  if (v == null || v === '' || !isNum(v)) return v == null ? '' : String(v);
  const n = +v, a = Math.abs(n);
  const s = a < 10000 ? a.toLocaleString(LOCALE, {maximumFractionDigits: 2})
    : a.toLocaleString(LOCALE, {notation: 'compact', maximumFractionDigits: 2});
  return (signed ? (n > 0 ? '+' : n < 0 ? '−' : '') : (n < 0 ? '−' : '')) + s;
}
function fmtP(p) {
  if (p == null || p === '' || !isNum(p)) return '';
  const n = +p;
  // never "−0%": a change that rounds to zero says how small it is
  if (Math.abs(n) < 0.005) return n === 0 ? '0%' : (n > 0 ? '+' : '−') + '<0.01%';
  return (n > 0 ? '+' : '−') + Math.abs(n).toLocaleString(LOCALE, {maximumFractionDigits: 2}) + '%';
}
function pctOf(d, base) { return isNum(d) && isNum(base) && +base !== 0 ? 100 * d / Math.abs(base) : null; }
const pretty = s => { if (!s) return ''; const t = String(s).replace(/_/g, ' '); return t.charAt(0).toUpperCase() + t.slice(1); };
const dispKey = k => k == null ? '' : Array.isArray(k) ? k.join(' | ') : String(k).split(SEP).join(' | ');
function fmtTime(t) { if (!t) return ''; const d = new Date(t); return isNaN(d) ? String(t) : d.toLocaleString(LOCALE, {year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit'}); }
function fmtDur(a, b) { const s = Math.max(0, (new Date(b) - new Date(a)) / 1000); return s < 60 ? s.toFixed(1) + ' s' : Math.floor(s / 60) + ' min ' + Math.round(s % 60) + ' s'; }
function fmtBytes(n) { n = +n; if (!isFinite(n)) return ''; const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0; while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; } return (i ? n.toLocaleString(LOCALE, {maximumFractionDigits: 1}) : fmtInt(n)) + ' ' + u[i]; }
const plural = (n, one, many) => fmtInt(n) + ' ' + (+n === 1 ? one : (many || one + 's'));

/**
 * Direction of "worse" for a measure: +1 = an increase is worse (RWA, EAD, capital, exposure),
 * -1 = an increase is better (collateral, eligible value, prices of collateral), 0 = neutral.
 */
function polarity(col) {
  const c = String(col || '').toLowerCase();
  if (/collateral|eligib|adjusted_value|market_value|coverage|cet1|tier1|own_funds|price|recover/.test(c)) return -1;
  if (/rwa|ead|pse|exposure|capital|addon|add_on|risk_weight|expected_loss|^el$|lgd|^pd$|pd_|haircut|loss|var$|shortfall/.test(c)) return 1;
  return 0;
}
function tone(col, delta) {
  if (!isNum(delta) || +delta === 0) return '';
  const p = polarity(col);
  if (!p) return 'neutral';
  return (+delta > 0) === (p > 0) ? 'worse' : 'better';
}
const toneColor = t => t === 'worse' ? 'var(--worse)' : t === 'better' ? 'var(--better)' : 'var(--neutral)';
const arrow = d => +d > 0 ? '▲' : +d < 0 ? '▼' : '';
/** Preferred order for headline measures. */
const PREFERRED = ['rwa', 'capital_requirement', 'ead', 'pse', 'exposure', 'collateral_value', 'expected_loss', 'notional', 'mtm', 'amount', 'value'];
function measureRank(c) {
  const i = PREFERRED.indexOf(String(c).toLowerCase());
  return i < 0 ? 100 : i;
}
const MEASURE_NAMES = {rwa: 'RWA', ead: 'EAD', pse: 'PSE', mtm: 'MTM', pd: 'PD', lgd: 'LGD', el: 'EL'};
const mName = c => MEASURE_NAMES[String(c).toLowerCase()] || pretty(c);

// ---------------------------------------------------------------- who am I, roles
/** /api/me: {user, roles[], authenticated, securityMode, fourEyes, appVersion}. Filled before the first route. */
let ME = {user: 'anonymous', roles: ['VIEWER', 'ANALYST', 'APPROVER', 'ADMIN'], authenticated: false, securityMode: 'none', fourEyes: false};
const NAME_KEY = 'recon.userName';
const localName = () => { try { return (localStorage.getItem(NAME_KEY) || '').trim(); } catch { return ''; } };
const can = role => (ME.roles || []).includes(role);
const ROLE_TXT = {ANALYST: 'an analyst', APPROVER: 'an approver', ADMIN: 'an administrator', VIEWER: 'a viewer'};
/** Attributes for a control that needs a role: disabled with an explanation when the user lacks it. */
const needs = role => can(role) ? '' : `disabled title="Needs the ${esc(role)} role (you are ${esc(ME.user)})" aria-disabled="true"`;

// ---------------------------------------------------------------- api
class ApiError extends Error {
  constructor(msg, status) { super(msg); this.status = status; }
}
async function api(path, opts = {}) {
  const headers = {...(opts.headers || {})};
  // security off: name the user for annotations and the audit trail (only when they chose a name)
  if (ME.securityMode === 'none' && localName()) headers['X-User'] = localName();
  const res = await fetch('/api' + path, {...opts, headers, credentials: 'same-origin'});
  const txt = await res.text();
  let body = null;
  try { body = txt ? JSON.parse(txt) : null; } catch { body = txt; }
  if (!res.ok) {
    let msg = (body && body.error) || (typeof body === 'string' && body.length < 300 && body) || res.statusText || ('HTTP ' + res.status);
    if (res.status === 401) { msg = 'You are not signed in. ' + msg; showAuthBar(); }
    else if (res.status === 403) msg = 'Not allowed: ' + msg;
    else if (res.status === 409) msg = 'Locked: ' + msg;
    throw new ApiError(msg, res.status);
  }
  return body;
}
const postJson = (path, obj) => api(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(obj)});
const delApi = path => api(path, {method: 'DELETE'});

function showAuthBar() {
  const bar = $('#authbar');
  if (!bar || ME.securityMode === 'none') return;
  bar.innerHTML = `<b>Sign-in needed.</b> This server requires a login (${esc(ME.securityMode)}).
    ${ME.securityMode === 'basic' ? '<button type="button" class="btn small" id="signin">Sign in</button>' : 'Open the app through your company sign-in page (auth proxy).'}`;
  bar.classList.remove('hide');
  const b = $('#signin');
  if (b) b.onclick = signIn;
}
/** Basic mode: a request that gets 401 with WWW-Authenticate makes the browser show its login dialog. */
async function signIn() {
  try {
    const r = await fetch('/api/jobs?limit=1', {credentials: 'same-origin'});
    if (r.ok) { await loadMe(); $('#authbar').classList.add('hide'); route(); }
    else toast('Sign-in failed or was cancelled. Reload the page to try again.', true);
  } catch (e) { toast(e.message, true); }
}

async function loadMe() {
  try { ME = await api('/me'); } catch { /* keep defaults: old server */ }
  if (ME.securityMode === 'none' && localName()) ME.user = localName();
  renderUser();
  return ME;
}
function renderUser() {
  $('#user-name').textContent = ME.securityMode === 'none' ? (localName() || 'Set your name') : (ME.authenticated ? ME.user : 'Not signed in');
  const shown = (ME.roles || []).filter(r => r !== 'VIEWER' || ME.roles.length === 1);
  $('#user-roles').textContent = ME.securityMode === 'none' ? 'security off' : shown.map(r => r.toLowerCase()).join(', ') || 'no role';
  $('#btn-user').title = ME.securityMode === 'none'
    ? 'Security is off. Set the name recorded on your annotations, sign-offs and runs.'
    : `Signed in as ${ME.user} (${(ME.roles || []).join(', ')}) · ${ME.securityMode} login${ME.fourEyes ? ' · four-eyes sign-off' : ''}`;
  $$('[data-role]').forEach(el => el.classList.toggle('hide', !can(el.dataset.role)));
}

function userDialog() {
  if (ME.securityMode !== 'none') {
    openDialog(`<h2 id="dlg-title">Signed in</h2>
      <dl class="kv"><dt>User</dt><dd>${esc(ME.user)}</dd><dt>Roles</dt><dd>${(ME.roles || []).map(r => `<span class="chip">${esc(r)}</span>`).join('') || 'none'}</dd>
      <dt>Login</dt><dd>${esc(ME.securityMode)}</dd><dt>Sign-off</dt><dd>${ME.fourEyes ? 'four-eyes: whoever ran a reconciliation cannot sign it off' : 'any approver'}</dd>
      <dt>Version</dt><dd>${esc(ME.appVersion || '')}</dd></dl>
      <p class="small muted">To sign out of basic login, close the browser.</p>
      <div class="dlg-actions"><button type="button" class="btn" data-close>Close</button></div>`);
    return;
  }
  openDialog(`<form method="dialog" id="namef"><h2 id="dlg-title">Your name</h2>
    <p class="small muted">Security is off on this server, so it cannot tell who you are. The name you enter is sent with your requests
      and recorded on your annotations, sign-offs, runs and in the audit trail. It is kept in this browser only.</p>
    <label class="f"><span>Name</span><input type="text" id="uname" value="${esc(localName())}" autocomplete="name" maxlength="80"></label>
    <div class="dlg-actions"><button type="button" class="btn ghost" data-close>Cancel</button><button class="btn" type="submit">Save</button></div></form>`);
  $('#namef').onsubmit = e => {
    e.preventDefault();
    try { localStorage.setItem(NAME_KEY, $('#uname').value.trim()); } catch { /* private mode */ }
    closeDialog(); loadMe(); toast('Name saved');
  };
  $('#uname').focus();
}

// ---------------------------------------------------------------- dialog
let dlgReturn = null;
function openDialog(html, cls) {
  const d = $('#dlg');
  dlgReturn = document.activeElement;
  d.className = cls || '';
  d.innerHTML = html;
  $$('[data-close]', d).forEach(b => b.onclick = () => closeDialog());
  if (!d.open) d.showModal();
  return d;
}
function closeDialog() {
  const d = $('#dlg');
  if (d.open) d.close();
  if (dlgReturn && dlgReturn.focus) try { dlgReturn.focus(); } catch { /* gone */ }
}
/**
 * App dialog instead of the browser's confirm(): resolves true when the user confirms.
 * opts: {title, okText, danger, html (extra body html)}.
 */
function appConfirm(message, opts = {}) {
  return new Promise(resolve => {
    let done = false;
    const finish = v => { if (done) return; done = true; resolve(v); };
    const d = openDialog(`<form method="dialog" id="cfm"><h2 id="dlg-title">${esc(opts.title || 'Please confirm')}</h2>
      <p class="cfm-msg">${esc(message)}</p>${opts.html || ''}
      <div class="dlg-actions"><button type="button" class="btn ghost" data-close id="cfm-no">Cancel</button>
      <button class="btn${opts.danger ? ' danger' : ''}" type="submit" id="cfm-yes">${esc(opts.okText || 'OK')}</button></div></form>`);
    d.addEventListener('close', () => finish(false), {once: true});
    $('#cfm').onsubmit = e => { e.preventDefault(); finish(true); closeDialog(); };
    $('#cfm-yes').focus();
  });
}
/** Downloads an API file with the same headers as api() (X-User when security is off), via fetch + blob. */
async function downloadApi(path, fallbackName) {
  const headers = {};
  if (ME.securityMode === 'none' && localName()) headers['X-User'] = localName();
  const res = await fetch('/api' + path, {headers, credentials: 'same-origin'});
  if (!res.ok) {
    let msg = res.statusText || ('HTTP ' + res.status);
    try { const b = JSON.parse(await res.text()); if (b && b.error) msg = b.error; } catch { /* not json */ }
    throw new ApiError(msg, res.status);
  }
  const blob = await res.blob();
  const cd = res.headers.get('Content-Disposition') || '';
  const m = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(cd);
  const name = m ? decodeURIComponent(m[1]) : fallbackName;
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url; a.download = name || 'download';
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
  return name;
}
function qs(obj) {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(obj)) {
    if (v == null || v === '') continue;
    if (Array.isArray(v)) v.forEach(x => q.append(k, x)); else q.set(k, v);
  }
  const s = q.toString();
  return s ? '?' + s : '';
}

function toast(msg, err) {
  const d = document.createElement('div');
  d.textContent = msg;
  if (err) d.className = 'err';
  $('#toast').appendChild(d);
  setTimeout(() => d.remove(), err ? 9000 : 3500);
  return d;
}

// ---------------------------------------------------------------- job cache & feed helpers
const JOBS = {};
async function loadJob(id, force) {
  if (!force && JOBS[id] && JOBS[id].status === 'DONE') return JOBS[id];
  const j = await api('/jobs/' + encodeURIComponent(id));
  JOBS[id] = j;
  return j;
}
const feedOf = (job, id) => job.feeds.find(f => f.id === id);
const feedName = (job, id) => { const f = feedOf(job, id); return f ? pretty(f.name || f.id) : pretty(id); };
const linkOf = (job, id) => job.links.find(l => l.id === id);
const sameCols = (a, b) => a && b && a.length === b.length && a.every((x, i) => x === b[i]);
/** A link that points at the target feed's key: each row references at most one row there (reference data). */
const isLookup = (job, l) => sameCols(l.toColumns, (feedOf(job, l.to) || {}).keyColumns);
function topFeeds(job) {
  const tos = new Set(job.links.map(l => l.to));
  const roots = job.feeds.filter(f => !tos.has(f.id));
  return roots.length ? roots : [job.feeds[0]];
}
/** Feeds that other feeds look up (reference data: securities, collateral, accounts, FX rates). */
const refFeeds = job => job.feeds.filter(f => job.links.some(l => l.to === f.id && isLookup(job, l)));

// ---------------------------------------------------------------- routing & trail
let CUR = null;          // node of the current page
let TRAIL = [];          // ancestors of the current page
let pollTimer = null;
let renderSeq = 0;

window.addEventListener('hashchange', route);
$('#btn-demo').onclick = async () => {
  try {
    toast('Starting demo reconciliation…');
    const j = await api('/demo', {method: 'POST'});
    location.hash = '#/job/' + j.id;
  } catch (e) { toast(e.message, true); }
};
$('#btn-user').onclick = userDialog;
document.addEventListener('DOMContentLoaded', async () => {
  await loadMe();
  if (ME.securityMode !== 'none' && !ME.authenticated) {
    // basic: the first protected call brings up the browser's login dialog; afterwards /me knows the user
    try { const r = await fetch('/api/jobs', {credentials: 'same-origin'}); if (r.ok) await loadMe(); else showAuthBar(); } catch { showAuthBar(); }
  }
  route();
});

function parseHash() {
  const h = location.hash || '#/history';
  const qi = h.indexOf('?');
  const path = (qi < 0 ? h : h.slice(0, qi)).replace(/^#\/?/, '').split('/').map(decodeURIComponent);
  const q = new URLSearchParams(qi < 0 ? '' : h.slice(qi + 1));
  return {path, q};
}

function readTrail(q) {
  try {
    const t = JSON.parse(q.get('t') || '[]');
    if (!Array.isArray(t)) return [];
    for (const n of t) if (n.ksid && !n.ks) { try { n.ks = JSON.parse(sessionStorage.getItem('recon.ks.' + n.ksid) || 'null') || undefined; } catch { /* gone */ } }
    return t;
  } catch { return []; }
}

/** Explicit key lists (e.g. the rows behind one cause) travel in the URL when short, else in sessionStorage. */
function keysToUrl(keys) {
  if (!keys || !keys.length) return {};
  if (keys.length <= 20) return {ks: JSON.stringify(keys)};
  const id = 'k' + Math.abs([...keys.join(SEP)].reduce((h, c) => (h * 31 + c.charCodeAt(0)) | 0, 7)).toString(36) + keys.length;
  try { sessionStorage.setItem('recon.ks.' + id, JSON.stringify(keys)); } catch { /* full: fall back to inline */ return {ks: JSON.stringify(keys)}; }
  return {ksid: id};
}
function keysFromUrl(q) {
  try {
    if (q.get('ks')) return JSON.parse(q.get('ks'));
    if (q.get('ksid')) { const v = sessionStorage.getItem('recon.ks.' + q.get('ksid')); return v ? JSON.parse(v) : 'expired'; }
  } catch { /* bad value */ }
  return null;
}

function sameNode(a, b) {
  return a && b && a.v === b.v && a.f === b.f && (a.k || '') === (b.k || '') && (a.l || '') === (b.l || '')
    && (a.d || '') === (b.d || '') && (a.g || []).join(SEP) === (b.g || []).join(SEP)
    && (a.l2 || '') === (b.l2 || '') && (a.g2 || []).join(SEP) === (b.g2 || []).join(SEP)
    && (a.ks || []).join(SEP) === (b.ks || []).join(SEP);
}

function slimNode(n) {
  const c = {v: n.v, f: n.f};
  if (n.l) { c.l = n.l; c.d = n.d; c.g = n.g; }
  if (n.l2) { c.l2 = n.l2; c.d2 = n.d2; c.g2 = n.g2; }
  if (n.ks && n.ks.length) { const u = keysToUrl(n.ks); if (u.ksid) c.ksid = u.ksid; else c.ks = n.ks; }
  else if (n.ksid) c.ksid = n.ksid;
  if (n.k) c.k = n.k;
  if (n.n) c.n = n.n;
  return c;
}
function nodeHash(jobId, node, trail) {
  const t = trail && trail.length ? JSON.stringify(trail.map(slimNode)) : null;
  const base = '#/job/' + encodeURIComponent(jobId);
  if (node.v === 'overview') return base;
  if (node.v === 'row') return base + '/row/' + encodeURIComponent(node.f) + qs({k: node.k, m: node.m, t});
  if (node.v === 'impact') return base + '/impact/' + encodeURIComponent(node.f) + qs({t});
  const v = node.view || {};
  const ks = node.ks && node.ks.length ? keysToUrl(node.ks) : node.ksid ? {ksid: node.ksid} : {};
  return base + '/feed/' + encodeURIComponent(node.f) + qs({link: node.l, dir: node.l ? node.d : null, g: node.l ? node.g : null,
    link2: node.l2, dir2: node.l2 ? node.d2 : null, g2: node.l2 ? node.g2 : null, ...ks,
    n: node.n, tab: v.tab, filter: v.filter, review: v.review, col: v.col, q: v.q, sort: v.sort, page: v.page || null, size: v.size && v.size !== 50 ? v.size : null, cols: v.cols, cf: v.cf || null, t});
}

/** Hash for a page reached from the current page: the current page joins the trail (loops are cut). */
function hashFrom(node) {
  let t = CUR && CUR.v !== 'overview' ? [...TRAIL, CUR] : [...TRAIL];
  const i = t.findIndex(n => sameNode(n, node));
  if (i >= 0) t = t.slice(0, i);
  if (CUR && sameNode(CUR, node)) t = [...TRAIL];
  return nodeHash(CUR.job, node, t);
}
function go(node) { location.hash = hashFrom(node); }

function route() {
  clearTimeout(pollTimer);
  renderSeq++;
  if ($('#dlg').open) closeDialog();
  const {path, q} = parseHash();
  const top = path[0] || 'history';
  $$('nav a').forEach(a => a.classList.toggle('on', a.getAttribute('href') === '#/' + top || (top === 'job' && a.id === 'nav-history')
    || (top === 'edit' && a.id === 'nav-new') || (top === 'template' && a.id === 'nav-templates')));
  CUR = null; TRAIL = [];
  window.scrollTo(0, 0);
  if (top === 'job' && path[1]) {
    const jobId = path[1], view = path[2] || 'overview';
    TRAIL = readTrail(q);
    if (view === 'feed') {
      CUR = {job: jobId, v: 'feed', f: path[3], l: q.get('link') || null, d: q.get('dir') || 'down', g: q.getAll('g'),
        l2: q.get('link2') || null, d2: q.get('dir2') || 'down', g2: q.getAll('g2'), ks: keysFromUrl(q), n: q.get('n') || '',
        view: {tab: q.get('tab') || '', filter: q.get('filter') || '', review: q.get('review') || '', col: q.get('col') || '', q: q.get('q') || '', sort: q.get('sort') || '',
          page: +(q.get('page') || 0), size: +(q.get('size') || 50), cols: q.get('cols') || '', cf: q.get('cf') || ''}};
      if (!CUR.l) { CUR.g = []; CUR.d = null; }
      if (!CUR.l2) { CUR.g2 = []; CUR.d2 = null; }
      if (CUR.ks === 'expired') {
        app.innerHTML = `<div class="panel">This list of rows was opened in another browser session and is no longer available. <a href="#/job/${esc(jobId)}">Back to the overview</a></div>`;
        return;
      }
      return withJob(jobId, showFeed);
    }
    if (view === 'row') { CUR = {job: jobId, v: 'row', f: path[3], k: q.get('k'), m: q.get('m') || null}; return withJob(jobId, showRow); }
    if (view === 'impact') { CUR = {job: jobId, v: 'impact', f: path[3]}; return withJob(jobId, showImpact); }
    CUR = {job: jobId, v: 'overview'};
    return withJob(jobId, showOverview);
  }
  if (top === 'feeds') return showFeeds();
  if (top === 'templates') return showTemplates();
  if (top === 'template' && path[1]) return showTemplate(path[1], q);
  if (top === 'audit') return showAudit(q);
  if (top === 'new') return showSetup(null, q);
  if (top === 'edit' && path[1]) return showSetup(path[1], q);
  return showHistory();
}

async function withJob(id, fn) {
  const seq = renderSeq;
  let j;
  try {
    j = await loadJob(id);
    if (j.status === 'DONE') await loadSignoff(j);
  } catch (e) { app.innerHTML = `<div class="panel">Could not load reconciliation ${esc(id)}: ${esc(e.message)} <a href="#/history">Back to the list</a></div>`; return; }
  if (seq !== renderSeq) return;
  if (j.status !== 'DONE') return showProgress(j);
  app.innerHTML = '<div class="loading">Loading…</div>';
  try { await fn(j, seq); } catch (e) { if (seq === renderSeq) app.innerHTML = `<div class="panel"><b>Could not show this view.</b> ${esc(e.message)}</div>`; console.error(e); }
}

function showProgress(j) {
  const ended = j.status === 'FAILED' || j.status === 'CANCELLED';
  const mine = (j.runIdentities || [j.runBy]).some(n => n && ME.user && String(n).toLowerCase() === String(ME.user).toLowerCase()) || (j.runBy || '').toLowerCase() === String(ME.user || '').toLowerCase();
  const mayCancel = !ended && (can('ADMIN') || (can('ANALYST') && mine));
  app.innerHTML = `<div class="pagehead"><div><h1>${esc(j.name)} <span class="badge ${j.status}">${j.status}</span></h1>
      <div class="sub">${esc(j.message || '')} · run by <b>${esc(j.runBy || 'unknown')}</b></div></div>
      <div class="row" style="margin:0">${mayCancel ? `<button type="button" class="btn danger" id="job-cancel">Cancel ${j.status === 'QUEUED' ? 'queued run' : 'run'}</button>` : ''}</div></div>
    <div class="panel">${j.status === 'CANCELLED' ? `<div class="infobox"><b>Cancelled</b>${j.cancelledBy ? ' by ' + esc(j.cancelledBy) : ''}.</div>`
      : j.error ? `<div class="warnbox"><b>The reconciliation failed:</b> ${esc(j.error)}</div>` : `<p>${j.status === 'QUEUED' ? 'Queued: it starts when a running reconciliation finishes.' : 'Running.'} This page refreshes by itself.</p>`}
    ${ended && can('ANALYST') ? `<p class="row"><button type="button" class="btn" id="job-rerun">Run again</button> <a class="btn ghost" href="#/edit/${esc(j.id)}">Fix the setup and re-run</a></p>` : ''}
    <div class="log" aria-label="Run log">${esc((j.log || []).join('\n'))}</div></div>`;
  if ($('#job-cancel')) $('#job-cancel').onclick = async () => {
    if (!await appConfirm(`Cancel reconciliation ${j.name}?`, {title: 'Cancel run', okText: 'Cancel run'})) return;
    try { await postJson(`/jobs/${j.id}/cancel`, {}); toast('Cancelled.'); delete JOBS[j.id]; route(); } catch (e) { toast(e.message, true); }
  };
  if ($('#job-rerun')) $('#job-rerun').onclick = async () => {
    try { const n = await postJson(`/jobs/${j.id}/rerun`, {}); toast('Started again as ' + n.id); location.hash = '#/job/' + encodeURIComponent(n.id); } catch (e) { toast(e.message, true); }
  };
  // refresh every second, but never under an open dialog (it would close the Cancel confirmation)
  const tick = () => {
    if (document.querySelector('dialog[open]')) { pollTimer = setTimeout(tick, 1000); return; }
    delete JOBS[j.id]; route();
  };
  if (!ended) pollTimer = setTimeout(tick, 1000);
}

// ---------------------------------------------------------------- breadcrumbs
function linkScopeText(job, n, l0, d, g0) {
  const l = linkOf(job, l0);
  const cols = l ? (d === 'up' ? l.fromColumns : l.toColumns) : [];
  const g = g0.map(dispKey);
  const gs = g.length > 3 ? g.slice(0, 3).join(', ') + ' +' + (g.length - 3) + ' more' : g.join(', ');
  if (sameCols(cols, (feedOf(job, n.f) || {}).keyColumns)) return gs;
  return cols.join('+') + ' = ' + gs;
}
function scopeText(job, n) {
  const fn = feedName(job, n.f);
  const parts = [];
  if (n.l && n.g && n.g.length) parts.push(linkScopeText(job, n, n.l, n.d, n.g));
  if (n.l2 && n.g2 && n.g2.length) parts.push(linkScopeText(job, n, n.l2, n.d2, n.g2));
  if (!parts.length && !(n.ks && n.ks.length)) return fn;
  if (n.ks && n.ks.length && !parts.length) return fn + (n.n ? '' : ' (' + plural(n.ks.length, 'selected row') + ')');
  const simple = parts.length === 1 && !parts[0].includes('=');
  return fn + (simple ? ' ' + parts[0] : ' where ' + parts.join(' and '));
}
function nodeLabel(job, n) {
  if (n.v === 'overview') return 'Overview';
  if (n.v === 'row') return feedName(job, n.f) + ' ' + dispKey(n.k);
  if (n.v === 'impact') return 'Impact of ' + feedName(job, n.f) + ' changes';
  return scopeText(job, n) + (n.n ? ' (' + n.n + ')' : '');
}
function crumbs(job) {
  const parts = [`<a href="#/job/${esc(job.id)}">Overview</a>`];
  TRAIL.forEach((n, i) => parts.push(`<a href="${esc(nodeHash(job.id, n, TRAIL.slice(0, i)))}">${esc(nodeLabel(job, n))}</a>`));
  if (CUR.v !== 'overview') parts.push(`<span class="cur" aria-current="page">${esc(nodeLabel(job, CUR))}</span>`);
  return `<nav class="crumbs" aria-label="Drill path">${parts.join('<span class="sep" aria-hidden="true">›</span>')}</nav>`;
}

// ================================================================ lineage diagram
function layers(job) {
  const depth = {};
  job.feeds.forEach(f => depth[f.id] = 0);
  for (let pass = 0; pass < job.feeds.length; pass++)
    for (const l of job.links) if (depth[l.from] != null && depth[l.to] != null && depth[l.to] < depth[l.from] + 1 && depth[l.from] + 1 < job.feeds.length) depth[l.to] = depth[l.from] + 1;
  const out = [];
  job.feeds.forEach(f => (out[depth[f.id]] = out[depth[f.id]] || []).push(f));
  return out.filter(Boolean);
}

function lineageHtml(job, opts = {}) {
  const cur = opts.current;
  return `<div class="lineage ${opts.compact ? 'compact' : ''}" data-lineage style="${opts.compact ? '' : 'gap:74px'}">
    ${layers(job).map(layer => `<div class="layer">${layer.map(f => {
      const s = f.summary || {};
      const od = f.status === 'ON_DEMAND' || f.onDemand;
      const st = od ? 'ON_DEMAND' : (s.status || f.status || '');
      const changed = s.matchedWithDiffs || 0, rem = s.onlyInA || 0, add = s.onlyInB || 0;
      const dq = s.dataQuality && s.dataQuality.verdict && s.dataQuality.verdict !== 'CLEAN' ? s.dataQuality.verdict : '';
      const rv = s.review;
      const label = od ? `diffed on demand, ${fmtInt(f.diffedCount || 0)} keys so far` : s.status === 'MATCH' ? 'matches' : `${changed} changed, ${rem} removed, ${add} added`;
      return `<${opts.static ? 'div' : 'a'} class="node ${st} ${cur === f.id ? 'cur' : ''}" data-node="${esc(f.id)}"
          ${opts.static ? '' : `href="${esc(opts.hrefFor ? opts.hrefFor(f) : '#')}"`} aria-label="${esc(feedName(job, f.id))}: ${esc(label)}">
        <div class="t"><span>${esc(feedName(job, f.id))}</span><span class="badge ${st}">${esc(st === 'ON_DEMAND' ? 'ON DEMAND' : st)}</span></div>
        <div class="k">key ${esc((f.keyColumns || []).join(' + '))}${dq ? ` <span class="badge DQ-${dq}" title="Data quality">${dq === 'ERRORS' ? 'data errors' : 'data warnings'}</span>` : ''}</div>
        ${od ? `<div class="s"><span>Diffed so far</span><span>${fmtInt(f.diffedCount || 0)} keys</span>
          <span>Changed</span><span class="${changed ? 'worse' : ''}">${fmtInt(changed)}</span></div>`
        : `<div class="s"><span>Rows A / B</span><span>${fmtInt(s.rowsA)} / ${fmtInt(s.rowsB)}</span>
          <span>Changed</span><span class="${changed ? 'worse' : ''}">${fmtInt(changed)}</span>
          <span>Removed / added</span><span class="${rem + add ? 'worse' : ''}">${fmtInt(rem)} / ${fmtInt(add)}</span>
          ${rv && rv.rowsWithIssues ? `<span>Unexplained</span><span class="${rv.unexplained ? 'warnc' : 'better'}">${fmtInt(rv.unexplained)} / ${fmtInt(rv.rowsWithIssues)}</span>` : ''}</div>`}</${opts.static ? 'div' : 'a'}>`;
    }).join('')}</div>`).join('')}</div>`;
}

function drawLineageEdges(job, root = app) {
  for (const box of $$('[data-lineage]', root)) {
    $$('svg', box).forEach(s => s.remove());
    const br = box.getBoundingClientRect();
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('width', box.scrollWidth); svg.setAttribute('height', box.scrollHeight);
    svg.setAttribute('aria-hidden', 'true');
    svg.innerHTML = '<defs><marker id="ah" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M0,0 L10,5 L0,10 z" fill="#8a94a1"/></marker></defs>';
    const compact = box.classList.contains('compact');
    for (const l of job.links) {
      const a = $(`[data-node="${CSS.escape(l.from)}"]`, box), b = $(`[data-node="${CSS.escape(l.to)}"]`, box);
      if (!a || !b) continue;
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      const x1 = ra.right - br.left + box.scrollLeft, y1 = ra.top + ra.height / 2 - br.top;
      const x2 = rb.left - br.left + box.scrollLeft - 2, y2 = rb.top + rb.height / 2 - br.top;
      const mx = (x1 + x2) / 2;
      const p = document.createElementNS(ns, 'path');
      p.setAttribute('d', `M${x1},${y1} C${mx},${y1} ${mx},${y2} ${x2},${y2}`);
      p.setAttribute('fill', 'none'); p.setAttribute('stroke', '#a3acb8'); p.setAttribute('stroke-width', '1.5');
      p.setAttribute('marker-end', 'url(#ah)');
      svg.appendChild(p);
      if (!compact) {
        const t = document.createElementNS(ns, 'text');
        t.setAttribute('x', mx); t.setAttribute('y', (y1 + y2) / 2 - 5); t.setAttribute('text-anchor', 'middle');
        t.setAttribute('class', 'edge-label');
        t.textContent = l.fromColumns.join('+');
        svg.appendChild(t);
      }
    }
    box.prepend(svg);
  }
}
window.addEventListener('resize', () => { if (CUR && JOBS[CUR.job]) drawLineageEdges(JOBS[CUR.job]); });

// ================================================================ cause rendering (shared by overview, feed and row pages)
function changeList(changes, max = 6) {
  if (!changes || !changes.length) return '';
  const shown = changes.slice(0, max);
  return shown.map(c => {
    const d = c.delta != null ? ` <span class="${tone(c.column, c.delta)}">(${fmtD(c.delta)}${c.pct != null ? ', ' + fmtP(c.pct) : ''})</span>` : '';
    return `<div><span class="muted">${esc(c.column)}</span> ${esc(isNum(c.a) ? fmtN(c.a) : c.a) || '<i>blank</i>'} → <b>${esc(isNum(c.b) ? fmtN(c.b) : c.b) || '<i>blank</i>'}</b>${d}</div>`;
  }).join('') + (changes.length > max ? `<div class="muted">+${changes.length - max} more</div>` : '');
}

function stepBox(job, st, cls = '', opts = {}) {
  const status = st.status === 'ONLY_A' ? '<span class="badge ONLY_A">removed in test run</span>' : st.status === 'ONLY_B' ? '<span class="badge ONLY_B">new in test run</span>' : '';
  const isRoot = cls.includes('root');
  return `<div class="step ${cls}"><div class="f">${esc(st.feedName ? pretty(st.feedName) : feedName(job, st.feed))}${isRoot ? ' · root cause' : ''}</div>
    <a class="key" href="${esc(hashFrom({v: 'row', f: st.feed, k: st.rawKey}))}" title="Why did this change?">${esc(st.key)}</a> ${status}
    <div class="ch">${changeList(st.changes)}</div>
    ${isRoot && opts.annotate !== false ? `<div class="stepact">${annBadge(opts.annotation)}
      <button type="button" class="btn link small" data-ann-cause="${esc(st.feed)}" data-ann-key="${esc(st.rawKey)}" data-ann-label="${esc(feedName(job, st.feed) + ' ' + st.key)}" ${annDisabled(job)} title="Reviews the reference row that changed: every row whose root causes are all reviewed counts as explained, wherever the change travelled">Review root cause (all rows it reaches)…</button></div>` : ''}</div>`;
}
const linkArrow = txt => `<div class="link-arrow" aria-hidden="true"><b>→</b>${esc(txt || '')}</div>`;

/** "Securities SEC0005: price 101.63 → 93.50" from a structured root change ({feed, key, status, changes, via}). */
function rootChangeTxt(job, rc) {
  const fn = pretty(feedOf(job, rc.feed) ? feedName(job, rc.feed) : (rc.feedName || rc.feed));
  if (rc.status === 'ONLY_A') return `${fn} ${rc.key} removed`;
  if (rc.status === 'ONLY_B') return `${fn} ${rc.key} added`;
  const ch = (rc.changes || []).slice(0, 2).map(c => `${c.column} ${fmtN(c.a)} → ${fmtN(c.b)}`).join(', ');
  return `${fn} ${rc.key}${ch ? ': ' + ch : ''}${(rc.changes || []).length > 2 ? ' …' : ''}`;
}
const rootViaTxt = (job, list) => [...new Set((list || []).flatMap(rc => (rc.via || []).map(v =>
  `${feedOf(job, v.feed) ? feedName(job, v.feed) : v.feedName || v.feed} ${(v.keys || []).slice(0, 3).join(', ')}${(v.keys || []).length > 3 ? ' …' : ''}`)))].join('; ');

/** Short headline for a driver, from the server's label and structured root changes. */
function driverHeadline(job, d, childName) {
  if (d.kind === 'MIXED' && d.rootChanges && d.rootChanges.length) {
    return {title: `${d.rootChanges.map(rc => rootChangeTxt(job, rc)).join(' + ')} + own change (${(d.ownInputColumns || []).join(', ')})`,
      via: rootViaTxt(job, d.rootChanges)};
  }
  if (d.kind === 'REFERENCE_CHANGE' && d.rootChanges && d.rootChanges.length) {
    return {title: d.rootChanges.map(rc => rootChangeTxt(job, rc)).join(' + '), via: rootViaTxt(job, d.rootChanges)};
  }
  if (d.kind === 'DUPLICATE') return {title: `${childName} rows with a duplicate key`};
  if (d.kind === 'REFERENCE_CHANGE' || d.kind === 'MIXED') {
    const m = /^(.*?)( \(via (.*)\))?$/.exec(d.label || '');
    const title = (m ? m[1] : d.label || '').replace(/^(\w+) /, (x, f) => pretty(feedOf(job, f) ? feedName(job, f) : f) + ' ');
    return {title, via: m && m[3] ? m[3] : ''};
  }
  if (d.kind === 'REMOVED') return {title: `${childName} removed in the test run`};
  if (d.kind === 'ADDED') return {title: `${childName} added in the test run`};
  if (d.kind === 'MOVED') return {title: d.from != null && d.to != null ? `${childName} moved from ${dispKey(d.from)} to ${dispKey(d.to)}` : d.label};
  const oi = d.ownInputColumns || (d.driverId && d.driverId.startsWith('OWN:') ? d.driverId.slice(4).split(',') : []);
  return {title: `${childName} own change${oi.length ? ' (' + oi.slice(0, 4).join(', ') + (oi.length > 4 ? ' …' : '') + ')' : ''}, no linked reference change drove it`};
}
const KIND_TXT = {REFERENCE_CHANGE: 'Reference data', OWN_CHANGE: 'Own change', MIXED: 'Reference + own change', DUPLICATE: 'Duplicate key',
  ADDED: 'Added', REMOVED: 'Removed', MOVED: 'Moved'};
const KIND_HELP = {REFERENCE_CHANGE: 'Only columns that depend on the changed reference row moved.',
  OWN_CHANGE: 'The rows changed input columns of their own; no linked reference change explains them.',
  MIXED: 'The rows moved because of the reference change AND their own inputs. The whole change is shown here, not split.',
  DUPLICATE: 'The key appears more than once on one side. Values are not compared reliably.'};

function ownColsHtml(d, max = 5) {
  const oc = d.ownColumns || [];
  if (!oc.length) return '';
  return oc.slice(0, max).map(c => `<span class="chip" title="${fmtInt(c.count)} of ${fmtInt(d.count)} rows changed ${esc(c.column)}">${esc(c.column)}${c.count !== d.count ? ' ' + fmtInt(c.count) : ''}</span>`).join('')
    + (oc.length > max ? `<span class="muted small"> +${oc.length - max}</span>` : '');
}

/** A share in % (0–100): whole numbers, one decimal below 10%, "<0.1%" for tiny non-zero shares. */
function fmtShare(p) {
  p = Math.abs(+p);
  if (p > 0 && p < 0.1) return '<0.1%';
  return (p < 10 && p !== Math.round(p) ? fmtN(p, 1) : fmtInt(Math.round(p))) + '%';
}

/** "3 of 10 unexplained" for a review-count object. */
function reviewCountHtml(rv) {
  if (!rv || !rv.rowsWithIssues) return '';
  const un = +rv.unexplained || 0;
  return `<span class="revc ${un ? 'open' : 'done'}" title="Rows with differences: ${fmtInt(rv.rowsWithIssues)}; expected ${fmtInt(rv.EXPECTED)}, explained ${fmtInt(rv.EXPLAINED)}, defect ${fmtInt(rv.DEFECT)}, open ${fmtInt(rv.OPEN)}, not reviewed ${fmtInt(rv.UNREVIEWED)}">${un ? `${fmtInt(un)} of ${fmtInt(rv.rowsWithIssues)} unexplained` : 'all explained'}</span>`;
}

/**
 * Ranked causes for one link of an /explain answer (drivers come ranked from the server).
 * ctx: {job, subject: {feed, key | null, label}, le: explain.links[i], parentDelta}
 */
function causesHtml(ctx) {
  const {job, le} = ctx;
  const m = le.measure;
  const childName = feedName(job, le.feed);
  if (!le.drivers || !le.drivers.length) return `<div class="empty">No ${esc(childName.toLowerCase())} rows changed${ctx.subject.key ? ' for this ' + esc(feedName(job, ctx.subject.feed).toLowerCase()) : ''}.</div>`;
  const maxAbs = Math.max(1e-9, ...le.drivers.map(d => Math.abs(+d.measureDelta || 0)));
  const main = le.drivers.filter(d => +d.measureDelta !== 0), quiet = le.drivers.length - main.length;
  // shares come from the server: |cause change| / sum of |cause changes| (gross), so they stay 0–100% even when causes
  // offset each other and the net change is near zero
  const offset = main.some(d => +d.measureDelta > 0) && main.some(d => +d.measureDelta < 0);
  return `${offset ? `<p class="small muted gross-note" title="Each share is the size of the cause's change divided by the sum of the sizes of all causes' changes of ${esc(mName(m))} (gross change${le.grossDelta != null ? ': ' + esc(fmtN(le.grossDelta)) : ''}). Causes push in opposite directions here, so a share of the net change would be meaningless.">Shares are of the gross change (causes push in opposite directions). <span aria-hidden="true">ⓘ</span></p>` : ''}
  <div class="causes">${le.drivers.map((d, i) => {
    const h = driverHeadline(job, d, childName);
    const md = +d.measureDelta || 0, t = tone(m, md);
    const w = Math.abs(md) / maxAbs * 50;
    const share = d.sharePct != null ? +d.sharePct : null;
    return `<div class="cause ${md === 0 && main.length ? 'quiet hide' : ''}" data-i="${i}">
      <button class="hd" type="button" aria-expanded="false">
        <span class="rank">${i + 1}</span>
        <span class="what"><span class="lbl">${esc(h.title)}</span>
          <div class="meta"><span class="badge ${d.kind}" title="${esc(KIND_HELP[d.kind] || '')}">${KIND_TXT[d.kind] || d.kind}</span>
            ${h.via ? ' via ' + esc(h.via) + ' · ' : ' · '}${plural(d.count, childName.toLowerCase() + ' row')}
            ${d.ownColumns && d.ownColumns.length ? ' · fields: ' + ownColsHtml(d) : ''}</div>
          <div class="meta">${annBadge(d.annotation)} ${reviewCountHtml(d.review)}</div></span>
        <span class="impact" title="Change in ${esc(mName(m))} attributed to this cause">
          <span class="num ${t}">${arrow(md)} ${esc(fmtD(md))} <span class="muted small">${share != null && isFinite(share) ? fmtShare(share) + (offset ? ' of gross change' : ' of change') : ''}</span></span>
          <span class="bar"><span class="mid"></span><i style="background:${toneColor(t || 'neutral')};${md >= 0 ? `left:50%;width:${w}%` : `right:50%;width:${w}%`}"></i></span>
        </span>
      </button>
      <div class="bd hide"></div></div>`;
  }).join('')}</div>
  ${quiet && main.length ? `<button type="button" class="btn link small" data-quiet style="margin-top:8px">Show ${plural(quiet, 'more cause')} with no effect on ${esc(mName(m))}</button>` : ''}`;
}

function causeBodyHtml(ctx, d) {
  const {job, le, subject} = ctx;
  const childName = feedName(job, le.feed);
  const m = le.measure;
  const parts = [];
  const deltas = Object.entries(d.deltas || {}).filter(([, v]) => +v !== 0).sort((a, b) => measureRank(a[0]) - measureRank(b[0]));
  const subj = `<div class="step subject"><div class="f">${esc(feedName(job, subject.feed))}</div><div class="key">${esc(subject.label)}</div>
      ${ctx.parentDelta != null ? `<div class="ch"><span class="muted">${esc(m)}</span> <b class="${tone(m, ctx.parentDelta)}">${fmtD(ctx.parentDelta)}</b> in total</div>` : ''}</div>`;
  const childBox = `<div class="step"><div class="f">${esc(childName)}</div><div class="key">${plural(d.count, 'row')}</div>
      <div class="ch">${deltas.slice(0, 4).map(([c, v]) => `<div><span class="muted">${esc(c)}</span> <span class="${tone(c, v)}">${fmtD(v)}</span></div>`).join('')}</div></div>`;
  const rootAnn = d.annotation && d.annotation.via === 'CAUSE' ? d.annotation : null;
  if (d.chains && d.chains.length) {
    parts.push(`<div class="small muted">How the change travels (${d.chains.length > 1 ? d.chains.length + ' sample paths' : 'one path'}): from the ${esc(feedName(job, subject.feed).toLowerCase())} through the ${esc(childName.toLowerCase())} that use it, to the reference row that changed. Click a key for its own explanation.</div>`);
    for (const ch of d.chains.slice(0, 6)) {
      parts.push(`<div class="chain">${subj}${linkArrow(le.label || 'contains')}${childBox}${ch.steps.map((s, j) =>
        linkArrow('uses') + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '', {annotation: rootAnn})).join('')}</div>`);
    }
    if (d.chains.length > 6) parts.push(`<p class="muted small">+${d.chains.length - 6} more paths</p>`);
  } else {
    parts.push(`<div class="chain">${subj}${linkArrow(le.label || 'contains')}${childBox}</div>`);
  }
  if (d.splitNote) parts.push(`<div class="infobox small split-note">${esc(d.splitNote)} To explain these rows, review the reference root cause${(d.rootCauses || []).length > 1 ? 's' : ''} and the own change (${esc((d.ownInputColumns || []).join(', '))}), or review this cause as a whole.</div>`);
  else if (d.kind === 'OWN_CHANGE' && d.ownInputColumns && d.ownInputColumns.length) parts.push(`<p class="small"><b>Own input columns:</b> ${d.ownInputColumns.map(c => `<span class="chip">${esc(c)}</span>`).join('')} <span class="muted">(columns derived from them are not counted)</span></p>`);
  if (d.kind === 'MOVED' && d.from != null) parts.push(`<p class="small">Link group in the baseline: <b>${esc(dispKey(d.from))}</b>; in the test run: <b>${esc(dispKey(d.to))}</b>.</p>`);
  if (deltas.length) parts.push(`<p class="small"><b>Total change over these ${esc(childName.toLowerCase())} rows:</b> ${deltas.map(([c, v]) => `<span class="chip">${esc(c)} <span class="${tone(c, v)}">${fmtD(v)}</span></span>`).join(' ')}</p>`);
  if (d.ownColumns && d.ownColumns.length) parts.push(`<p class="small"><b>Fields that changed on these rows:</b> ${ownColsHtml(d, 20)}</p>`);
  const samples = d.samples || [];
  parts.push(`<p class="small"><b>${esc(childName)}${d.count > samples.length ? ` (first ${samples.length} of ${fmtInt(d.count)})` : ''}:</b> ${samples.map(k => {
    const raw = k.join(SEP);
    return `<a class="chip" href="${esc(hashFrom({v: 'row', f: le.feed, k: raw}))}">${esc(dispKey(k))}</a>`;
  }).join(' ')}</p>`);
  if (d.annotation) parts.push(`<div class="annline">${annBadge(d.annotation)} ${annText(d.annotation)}</div>`);
  // actions
  const acts = [];
  const sc = d.scope;
  if (sc && sc.keys && sc.keys.length) {
    acts.push(`<a class="btn small ghost" href="${esc(hashFrom({v: 'feed', f: sc.feed || le.feed, ks: sc.keys, n: (d.kind === 'REFERENCE_CHANGE' ? 'affected by ' : '') + driverHeadline(job, d, childName).title.slice(0, 60), view: {tab: 'issues', sort: le.measure}}))}">Show ${sc.truncated ? 'first ' + fmtInt(sc.keys.length) + ' of ' : ''}these ${plural(sc.total, childName.toLowerCase() + ' row')}</a>`);
  }
  if (d.driverId) acts.push(`<button type="button" class="btn small" data-ann-driver="${esc(d.driverId)}" data-ann-feed="${esc(le.feed)}" data-ann-label="${esc(driverHeadline(job, d, childName).title)}" ${annDisabled(job)} title="Reviews this cause as a whole: every ${esc(childName.toLowerCase())} row it explains (${fmtInt(d.count)} here)">Review this cause (its ${plural(d.count, 'row')})…</button>`);
  for (const r of (d.rootCauses || []).slice(0, 3)) {
    acts.push(`<a class="btn small ghost" href="${esc(hashFrom({v: 'row', f: r.feed, k: r.rawKey}))}">Explain ${esc(feedName(job, r.feed))} ${esc(r.key)}</a>`);
    if (job.links.some(l => l.to === r.feed && isLookup(job, l)))
      acts.push(`<a class="btn small ghost" href="${esc(hashFrom({v: 'impact', f: r.feed}))}">Impact of all ${esc(feedName(job, r.feed).toLowerCase())} changes</a>`);
  }
  if (acts.length) parts.push(`<div class="row" style="margin:6px 0 0">${acts.join('')}</div>`);
  return parts.join('');
}

function reconHtml(job, rec, parentName, childName) {
  if (!rec) return '';
  const un = +rec.unexplained || 0, pd = +rec.parentDelta || 0;
  const significant = Math.abs(un) > Math.max(1, Math.abs(pd) * 0.001);
  const ex = +rec.explainedDelta || 0;
  const hasReview = rec.reviewedDelta != null;
  const rv = +rec.reviewedDelta || 0, urv = rec.unreviewedDelta != null ? +rec.unreviewedDelta : pd - rv;
  const rvPct = rec.reviewedPct != null ? Math.max(0, Math.min(100, +rec.reviewedPct)) : (pd ? Math.max(0, Math.min(100, 100 * rv / pd)) : 0);
  const open = Math.abs(urv) > Math.max(0.005, Math.abs(pd) * 0.0001);
  return `<div class="recon ${hasReview ? 'five' : ''}" role="group" aria-label="Measure reconciliation">
    <div class="box"><div class="l">Change in ${esc(parentName)} ${esc(mName(rec.column))}</div><div class="v ${tone(rec.column, pd)}">${fmtD(pd)}</div></div>
    <div class="box"><div class="l">Attributed to ${esc(childName.toLowerCase())} causes</div><div class="v">${fmtD(ex)}</div>
      <div class="small muted">${rec.explainedPct != null ? fmtN(rec.explainedPct, 1) + '% of the change' : ''}</div></div>
    <div class="box ${significant ? 'unexpl' : 'ok'}"><div class="l">Not attributed</div><div class="v">${fmtD(un)}</div>
      <div class="small">${significant ? 'Not accounted for by linked rows: check aggregation, scope or rounding.' : 'Fully attributed'}</div></div>
    ${hasReview ? `<div class="box ${open ? 'unexpl' : 'ok'} key-box"><div class="l"><b>Still unexplained</b> (not yet reviewed as expected / explained)</div>
      <div class="v">${fmtD(urv)}</div>
      <div class="stack" aria-label="${fmtN(rvPct, 1)}% reviewed"><i style="width:${rvPct}%;background:var(--better)"></i></div>
      <div class="small">${fmtD(rv)} reviewed (${fmtN(rvPct, 1)}%)</div></div>` : ''}
  </div>`;
}

function bindCauses(el, ctx, onChange) {
  const q = $('[data-quiet]', el);
  if (q) q.onclick = () => { $$('.cause.quiet', el).forEach(c => c.classList.remove('hide')); q.remove(); };
  $$('.cause', el).forEach(c => {
    const btn = $('.hd', c), bd = $('.bd', c);
    btn.onclick = () => {
      const open = bd.classList.contains('hide');
      if (open && !bd.innerHTML) { bd.innerHTML = causeBodyHtml(ctx, ctx.le.drivers[+c.dataset.i]); bindAnnButtons(bd, ctx.job, onChange); }
      bd.classList.toggle('hide', !open);
      btn.setAttribute('aria-expanded', String(open));
    };
  });
}

/**
 * "What changed and why" block for a subject: one tab per outgoing link, measure picker, reconciliation (incl. how much
 * is still unexplained after review) and ranked causes. subject.req = the /explain request body ({feed, key} or
 * {feed, keys} or {feed, link, group, ...}); without key/keys/link it covers the whole feed.
 */
async function whyBlock(el, job, subject, opts = {}) {
  let exp = opts.explain;
  let linkIdx = 0;
  const req = subject.req || {feed: subject.feed, key: subject.key || undefined};
  const reload = async measure => {
    el.style.opacity = .5;
    try { exp = await postJson(`/jobs/${job.id}/explain`, {...req, measure}); if (opts.filter) exp.links = exp.links.filter(opts.filter); }
    catch (err) { toast(err.message, true); }
    el.style.opacity = 1;
    render();
  };
  const render = () => {
    const links = (exp.links || []).filter(l => l.drivers);
    if (!links.length) { el.innerHTML = `<div class="empty">${esc(feedName(job, subject.feed))} has no linked datasets to explain the change.</div>`; return; }
    const le = links[Math.min(linkIdx, links.length - 1)];
    const rec = le.reconciliation || null;
    const parentDelta = rec ? rec.parentDelta : null;
    const ctx = {job, subject, le, parentDelta};
    const od = le.onDemand || (feedOf(job, le.feed) || {}).status === 'ON_DEMAND';
    el.innerHTML = `
      ${links.length > 1 ? `<div class="tabs" role="tablist" aria-label="Linked dataset to follow">${links.map((l, i) =>
        `<button type="button" role="tab" data-li="${i}" class="${l === le ? 'on' : ''}" aria-selected="${l === le}">${esc(l.label || feedName(job, l.feed))} <span class="muted small">(${esc(feedName(job, l.feed))})</span></button>`).join('')}</div>` : ''}
      <div class="row center" style="margin-bottom:4px">
        ${(le.measures || []).length ? `<label class="f">Measure<select data-measure>${(le.measures || []).map(c => `<option value="${esc(c)}" ${c === le.measure ? 'selected' : ''}>${esc(mName(c))}</option>`).join('')}</select></label>` : ''}
        <span class="small muted">Causes are ranked by their effect on ${esc(mName(le.measure))}: the summed change of the ${esc(feedName(job, le.feed).toLowerCase())} rows they explain. Click a cause for the full path and to review it.</span>
      </div>
      ${od ? `<div class="infobox small">${esc(feedName(job, le.feed))} is diffed on demand: only the rows needed for this explanation were compared.</div>` : ''}
      ${reconHtml(job, rec, subject.key ? subject.label : (subject.scopeLabel || feedName(job, subject.feed)), feedName(job, le.feed))}
      ${causesHtml(ctx)}`;
    $$('[data-li]', el).forEach(b => b.onclick = () => { linkIdx = +b.dataset.li; render(); });
    if ($('[data-measure]', el)) $('[data-measure]', el).onchange = e => reload(e.target.value);
    bindCauses(el, ctx, () => { invalidateJob(job.id); route(); });
    if (opts.openFirst) { const b = $('.cause:not(.hide) .hd', el); if (b) b.click(); }
  };
  if (!exp) { exp = await postJson(`/jobs/${job.id}/explain`, req); if (opts.filter) exp.links = exp.links.filter(opts.filter); }
  render();
  return exp;
}

// ================================================================ overview
/** "3 values excluded" note for a total: unparseable values of a numeric column are left out of its totals. */
function exclNote(c, side) {
  const a = +c.parseErrorsA || 0, b = +c.parseErrorsB || 0;
  const n = side === 'A' ? a : side === 'B' ? b : a + b;
  if (!n) return '';
  return `<span class="excl-note" title="Unparseable values are left out of the total${side ? '' : ` (A ${fmtInt(a)}, B ${fmtInt(b)})`}: see Data quality">⚠ ${plural(n, 'value')} excluded</span>`;
}
/** True when a column of a feed is a numeric measure by its rule (or default type) or a known measure name. */
function isMeasureCol(job, feedId, col) {
  const sf = ((job.setup || {}).feeds || []).find(f => f.id === feedId);
  const cfg = (sf && sf.config) || {};
  const r = (cfg.columns || {})[col];
  const type = String((r && r.type) || cfg.defaultType || '').toUpperCase();
  return type === 'NUMERIC' || measureRank(col) < 100;
}
function kpisHtml(job, feedId, sum, max = 6) {
  // which measures get a tile: known measures (rwa, ead, …) that changed, then the other numeric columns that changed,
  // most mismatching rows first, then the biggest relative total change (wide feeds: not just the first columns)
  const cols = (sum.columns || []).filter(c => c.numeric && c.totalDiff != null);
  const pref = c => measureRank(c.column) < 100, moved = c => +c.totalDiff !== 0;
  const tier = c => moved(c) ? (pref(c) ? 0 : 1) : (pref(c) ? 2 : 3);
  cols.sort((a, b) => tier(a) - tier(b) || (pref(a) && pref(b) ? measureRank(a.column) - measureRank(b.column) : 0)
    || (+b.mismatches || 0) - (+a.mismatches || 0) || Math.abs(+b.totalDiffPct || 0) - Math.abs(+a.totalDiffPct || 0));
  // a measure the test run no longer has: shown as missing, never silently dropped
  const missing = (sum.columnsOnlyInA || []).filter(c => isMeasureCol(job, feedId, c)).sort((a, b) => measureRank(a) - measureRank(b));
  const shown = cols.slice(0, Math.max(1, max - missing.length));
  if (!shown.length && !missing.length) return '';
  const missTile = c => `<a class="kpi kpi-missing" href="${esc(hashFrom({v: 'feed', f: feedId}))}" style="text-decoration:none;color:inherit" title="${esc(c)} is in the baseline file but not in the test-run file, so it was not compared">
      <div class="n">${esc(mName(c))}</div><div class="dv worse">missing in test run</div><div class="ab">column not in the test-run file · not compared</div></a>`;
  return `<div class="kpis">${missing.map(missTile).join('')}${shown.map(c => {
    const t = tone(c.column, c.totalDiff);
    const href = hashFrom({v: 'feed', f: feedId, view: {tab: 'changed', col: +c.mismatches ? c.column : '', sort: c.column}});
    return `<a class="kpi" href="${esc(href)}" style="text-decoration:none;color:inherit" title="Rows where ${esc(c.column)} differs, biggest change first">
      <div class="n">${esc(mName(c.column))}</div>
      <div class="dv ${t}">${+c.totalDiff ? arrow(c.totalDiff) + ' ' : ''}${esc(fmtC(c.totalDiff, true))} <span class="pc ${t}">${esc(fmtP(c.totalDiffPct))}</span></div>
      <div class="ab" title="${esc(fmtN(c.totalA))} → ${esc(fmtN(c.totalB))}">${esc(fmtC(c.totalA))} → ${esc(fmtC(c.totalB))} · ${plural(c.mismatches, 'row')} ${+c.mismatches === 1 ? 'differs' : 'differ'}</div>${exclNote(c) ? `<div>${exclNote(c)}</div>` : ''}</a>`;
  }).join('')}</div>`;
}

/** Caveats under the headline "unexplained" amount: rows not kept for review, and offsetting changes. */
function heroNote(rv, headM) {
  const col = headM.column, un = +((rv.unexplainedDeltas || {})[col] || 0), td = +headM.totalDiff || 0;
  const notes = [];
  if (+rv.notKeptUnexplained > 0) {
    const nkd = (rv.notKeptDeltas || {})[col];
    notes.push(`incl. ${nkd != null ? esc(fmtD(nkd)) + ' in ' : ''}${plural(+rv.notKeptUnexplained, 'row')} not kept for review (exact total change minus the kept rows)`);
  }
  if (Math.abs(un) > Math.abs(td) * 1.0001 + 0.005)
    notes.push('rows changed in opposite directions offset each other in the net change, so the unexplained part is larger than the net change');
  return notes.length ? `<div class="small hero-note">${notes.join('; ')}.</div>` : '';
}

async function showOverview(job, seq) {
  const tops = topFeeds(job);
  const top = tops[0];
  const sum = top.summary || {};
  const refs = refFeeds(job);
  const so = SIGNOFF[job.id] || {};
  const anyDiff = job.feeds.some(f => f.status === 'DIFF');
  const rv = job.review || {};
  const topRv = sum.review || {};
  // headline measure: one whose change is still unexplained, else one that changed, else the preferred measure
  const ud0 = topRv.unexplainedDeltas || {};
  const headM = (sum.columns || []).filter(c => c.numeric && c.totalDiff != null)
    .sort((a, b) => (+(ud0[b.column] || 0) !== 0) - (+(ud0[a.column] || 0) !== 0) || (+b.totalDiff !== 0) - (+a.totalDiff !== 0) || measureRank(a.column) - measureRank(b.column))[0];
  const schemaFeeds = job.feeds.filter(f => schemaItems(f).length);
  const schemaN = +rv.schemaIssues || 0;
  const dqBad = job.feeds.filter(f => f.summary && f.summary.dataQuality && f.summary.dataQuality.verdict !== 'CLEAN');
  app.innerHTML = `
    <div class="pagehead"><div><h1>${esc(job.name)} <span class="badge ${anyDiff ? 'DIFF' : 'MATCH'}">${anyDiff ? 'DIFFERENCES' : 'ALL MATCH'}</span>
        ${signoffBadge(so)}</h1>
      <div class="sub">${plural(job.feeds.length, 'dataset')} · ${plural(job.links.length, 'link')} · run by <b>${esc(job.runBy || 'unknown')}</b>
        ${esc(fmtTime(job.created))}${job.finished && job.started ? ` · ${fmtDur(job.started, job.finished)}` : ''}
        ${job.template ? ` · template <a href="#/template/${encodeURIComponent(job.template)}">${esc(job.template)}</a> v${esc(job.templateVersion)}` : ''} · id <span class="mono">${esc(job.id)}</span></div></div>
      <div class="row" style="margin:0">
        ${can('ANALYST') ? `<a class="btn ghost" href="#/edit/${esc(job.id)}">Edit rules and re-run</a>` : ''}
        ${can('ADMIN') ? `<button type="button" class="btn ghost" id="savetpl">Save as template</button>` : ''}
        <a class="btn ghost" data-export="/jobs/${esc(job.id)}/export${esc(qs({feed: top.id}))}" href="/api/jobs/${esc(job.id)}/export${qs({feed: top.id})}">Export ${esc(feedName(job, top.id))} to Excel</a></div>
    </div>
    <section class="reviewbar ${rv.unexplained ? 'open' : 'done'}" aria-label="Review status">
      <div class="big"><div class="v">${fmtInt(rv.unexplained || 0)}</div><div class="l">of ${[(rv.rowsWithIssues || 0) - schemaN || !schemaN ? plural((rv.rowsWithIssues || 0) - schemaN, 'row') + ' with differences' : '', schemaN ? plural(schemaN, 'schema change') : ''].filter(Boolean).join(' and ')} <b>still unexplained</b></div></div>
      ${headM && +headM.totalDiff ? `<div class="big" id="head-unexpl"><div class="v ${+(ud0[headM.column] || 0) ? 'warnc' : 'better'}">${esc(fmtD(ud0[headM.column] || 0))}</div>
        <div class="l">of the ${esc(fmtD(headM.totalDiff))} ${esc(feedName(job, top.id).toLowerCase())} ${esc(mName(headM.column))} change is unexplained${heroNote(topRv, headM)}</div></div>`
        : headM && (+topRv.unexplained || 0) - (+topRv.schemaUnexplained || 0) > 0 ? `<div class="big" id="head-unexpl"><div class="v warnc">${fmtInt(topRv.unexplained - (+topRv.schemaUnexplained || 0))}</div>
        <div class="l">${esc(feedName(job, top.id).toLowerCase())} row${topRv.unexplained - (+topRv.schemaUnexplained || 0) === 1 ? '' : 's'} still unexplained; the ${esc(mName(headM.column))} total did not change</div></div>` : ''}
      <div class="feedrev">${job.feeds.filter(f => f.summary && f.summary.review && f.summary.review.rowsWithIssues).map(f => `<a href="${esc(hashFrom({v: 'feed', f: f.id, view: {tab: 'issues', review: f.summary.review.unexplained ? 'unexplained' : ''}}))}">${esc(feedName(job, f.id))}</a> ${reviewCountHtml(f.summary.review)}`).join('<br>') || '<span class="better">No differences to review.</span>'}</div>
      <div class="spacer"></div>
      <div><div class="small muted">Sign-off</div>${signoffBadge(so, true)}<div><a href="#signoff" class="small">${so.state === 'APPROVED' ? 'View sign-off' : can('APPROVER') ? 'Approve or reject' : 'Details'}</a></div></div>
    </section>
    ${schemaFeeds.map(f => schemaBannerHtml(job, f.id, schemaItems(f), {link: true, review: true})).join('')}
    ${notKeptNoticeHtml(job, job.feeds.map(f => ({id: f.id, rv: (rv.feeds || {})[f.id] || (f.summary || {}).review})))}
    <div id="stale"></div>
    ${dqBad.length ? `<div class="warnbox" role="alert"><b>Data quality:</b> ${dqBad.map(f => `<a href="${esc(hashFrom({v: 'feed', f: f.id}))}#dq">${esc(feedName(job, f.id))}</a> <span class="badge DQ-${esc(f.summary.dataQuality.verdict)}">${esc(f.summary.dataQuality.verdict)}</span> ${esc(dqShort(f.summary.dataQuality))}`).join(' · ')}</div>` : ''}
    <section class="panel" aria-labelledby="h-lin"><div class="panel-h"><h2 id="h-lin">Datasets and how they link</h2>
      <span class="small muted">Each box is one dataset compared baseline (A) vs test run (B). Click a box to open its differences.</span></div>
      ${lineageHtml(job, {hrefFor: f => hashFrom({v: 'feed', f: f.id})})}</section>
    <h2 style="margin-top:4px">${esc(feedName(job, top.id))}: headline measures <span class="small muted" style="font-weight:400">total over all rows, test run minus baseline</span></h2>
    ${kpisHtml(job, top.id, sum)}
    <div class="grid-60">
      <section class="panel" aria-labelledby="h-why"><div class="panel-h"><h2 id="h-why">What changed and why</h2>
        <span class="small muted">${esc(feedName(job, top.id))} changes, explained by the linked datasets</span></div>
        <div id="why"><div class="loading">Working out root causes…</div></div></section>
      <div>
        <section class="panel" id="signoff" aria-labelledby="h-so"><div class="panel-h"><h2 id="h-so">Review and sign-off</h2></div><div id="sopanel"></div></section>
        <section class="panel" aria-labelledby="h-ref"><div class="panel-h"><h2 id="h-ref">Reference data changes</h2></div><div id="refs"><div class="loading">Loading…</div></div></section>
        <section class="panel" aria-labelledby="h-files"><h2 id="h-files">Datasets compared</h2>
          <div style="overflow-x:auto"><table><thead><tr><th>Dataset</th><th>Data quality</th><th class="num">Changed</th><th class="num">Removed</th><th class="num">Added</th><th class="num">Unexplained</th></tr></thead><tbody>
          ${job.feeds.map(f => { const s = f.summary || {}; const od = f.status === 'ON_DEMAND'; const r = s.review || {}; return `<tr><td class="wrap"><a href="${esc(hashFrom({v: 'feed', f: f.id}))}">${esc(feedName(job, f.id))}</a>
            ${od ? ` <span class="badge ON_DEMAND">ON DEMAND</span><div class="small muted">${fmtInt(f.diffedCount || 0)} keys diffed so far</div>` : ''}</td>
            <td>${s.dataQuality ? `<span class="badge DQ-${esc(s.dataQuality.verdict)}">${esc(s.dataQuality.verdict)}</span>` : ''}</td>
            <td class="num ${s.matchedWithDiffs ? 'worse' : ''}">${fmtInt(s.matchedWithDiffs)}</td><td class="num ${s.onlyInA ? 'worse' : ''}">${fmtInt(s.onlyInA)}</td><td class="num ${s.onlyInB ? 'worse' : ''}">${fmtInt(s.onlyInB)}</td>
            <td class="num ${r.unexplained ? 'warnc' : ''}">${r.rowsWithIssues ? (r.unexplained ? `<a href="${esc(hashFrom({v: 'feed', f: f.id, view: {tab: 'issues', review: 'unexplained'}}))}" title="List the unexplained rows">${fmtInt(r.unexplained)}</a>` : fmtInt(r.unexplained)) : ''}</td></tr>`; }).join('')}
          </tbody></table></div></section>
        <section class="panel" aria-labelledby="h-prov"><details id="prov"><summary><h2 id="h-prov" style="display:inline">Run details and input files</h2> <span class="small muted">who, when, version, file fingerprints</span></summary>
          ${provenanceHtml(job)}</details></section>
      </div>
    </div>`;
  requestAnimationFrame(() => drawLineageEdges(job));
  bindAnnButtons(app, job, () => { invalidateJob(job.id); route(); });
  if ($('#savetpl')) $('#savetpl').onclick = () => saveTemplateDialog(job);
  signoffPanel($('#sopanel'), job);
  whyBlock($('#why'), job, {feed: top.id, key: null, label: 'All rows', req: {feed: top.id}}, {openFirst: true})
    .catch(e => { $('#why').innerHTML = `<div class="empty">Could not explain: ${esc(e.message)}</div>`; });
  // reference feeds: impact + stale checks
  const impacts = await Promise.all(refs.map(f => api(`/jobs/${job.id}/impact` + qs({feed: f.id, limit: 500})).then(r => [f, r]).catch(() => [f, []])));
  if (seq !== renderSeq) return;
  const stale = [];
  let dismissed = 0;
  impacts.forEach(([f, rows]) => rows.forEach(r => (r.usedBy || []).forEach(u => { if (u.warning && u.warningDismissed) dismissed++; else if (u.warning) stale.push({f, r, u}); })));
  const staleBox = (list, level) => {
    const byFeed = new Map();
    list.forEach(s => { if (!byFeed.has(s.f.id)) byFeed.set(s.f.id, []); byFeed.get(s.f.id).push(s); });
    return [...byFeed.entries()].map(([fid, l]) => {
      const users = l.reduce((a, s) => a + (+s.u.rowsA || 0), 0);
      const keys = l.slice(0, 5).map(s => `<a href="${esc(hashFrom({v: 'row', f: fid, k: s.r.rawKey}))}">${esc(dispKey(s.r.key))}</a>`).join(', ') + (l.length > 5 ? ', …' : '');
      const uname = esc(feedName(job, l[0].u.feed).toLowerCase());
      return level === 'STALE'
        ? `${plural(l.length, feedName(job, fid).toLowerCase() + ' row')} changed ${l.length === 1 ? 'its' : 'their'} own values (${keys}) but none of the ${plural(users, uname + ' row')} that use ${l.length === 1 ? 'it' : 'them'} changed. They may not have been recalculated in the test run.
          <a href="${esc(hashFrom({v: 'impact', f: fid}))}">Review ${esc(feedName(job, fid).toLowerCase())} impact</a>`
        : `${plural(l.length, feedName(job, fid).toLowerCase() + ' row')} changed only because of upstream reference data (${keys}) and the ${plural(users, uname + ' row')} using ${l.length === 1 ? 'it' : 'them'} did not move. Usually caps or floors.
          <a href="${esc(hashFrom({v: 'impact', f: fid}))}">Check</a>`;
    }).join('<br>');
  };
  const sStale = stale.filter(s => s.u.warningLevel !== 'CHECK'), sCheck = stale.filter(s => s.u.warningLevel === 'CHECK');
  $('#stale').innerHTML = (sStale.length ? `<div class="warnbox" role="alert" id="stale-stale"><b>Possible stale data.</b> ${staleBox(sStale, 'STALE')}</div>` : '')
    + (sCheck.length ? `<div class="checkbox small" id="stale-check"><b>Worth a check (lower priority).</b> ${staleBox(sCheck, 'CHECK')}</div>` : '')
    + (dismissed ? `<div class="small muted" id="stale-dismissed">${plural(dismissed, 'stale-data warning')} reviewed and dismissed.</div>` : '');
  $('#refs').innerHTML = impacts.length ? impacts.map(([f, rows]) => {
    const s = f.summary || {};
    const od = f.status === 'ON_DEMAND';
    const nStale = rows.filter(r => (r.usedBy || []).some(warnStale)).length;
    return `<div style="margin-bottom:12px"><div class="row center" style="margin-bottom:4px"><b>${esc(feedName(job, f.id))}</b>
        <span class="badge ${od ? 'ON_DEMAND' : s.status}">${od ? 'ON DEMAND' : esc(s.status)}</span>
        <span class="small muted">${od ? fmtInt(f.diffedCount || 0) + ' keys diffed so far · ' : ''}${plural(s.matchedWithDiffs || 0, 'changed row')}, ${fmtInt(s.onlyInA || 0)} removed, ${fmtInt(s.onlyInB || 0)} added${nStale ? ` · <span class="badge STALE">${nStale} possibly stale</span>` : ''}</span>
        <span class="spacer"></span><a class="btn small ghost" href="${esc(hashFrom({v: 'impact', f: f.id}))}">Impact view</a></div>
      ${rows.length ? `<table><tbody>${rows.slice(0, 4).map(r => `<tr class="clickable" data-href="${esc(hashFrom({v: 'row', f: f.id, k: r.rawKey}))}">
          <td class="key"><a href="${esc(hashFrom({v: 'row', f: f.id, k: r.rawKey}))}">${esc(dispKey(r.key))}</a></td>
          <td class="wrap small">${r.status === 'DIFF' ? (r.changes || []).slice(0, 2).map(c => `${esc(c.column)} ${esc(fmtN(c.a))} → <b>${esc(fmtN(c.b))}</b>`).join('; ') : `<span class="badge ${r.status}">${r.status === 'ONLY_A' ? 'removed' : 'added'}</span>`}</td>
          <td class="num small">used by ${fmtInt(r.referencingRows)}${(r.usedBy || []).some(warnStale) ? ' <span class="badge STALE">stale?</span>' : (r.usedBy || []).some(warnOpen) ? ' <span class="badge CHECK">check</span>' : ''}</td></tr>`).join('')}</tbody></table>
        ${rows.length > 4 ? `<div class="small muted">+${rows.length - 4} more</div>` : ''}` : `<div class="small muted">${od ? 'Changes appear here once rows are diffed (drill into them).' : 'No changes.'}</div>`}</div>`;
  }).join('') : '<div class="small muted">No dataset in this reconciliation is used as reference data.</div>';
  $$('#refs tr[data-href]').forEach(tr => tr.onclick = e => { if (e.target.tagName !== 'A') location.hash = tr.dataset.href; });
}

// ---------------------------------------------------------------- stale-data warnings
// usedBy entries carry warningLevel STALE (the row changed its own values, users did not move) or CHECK (it changed only
// because of upstream reference data, users did not move: usually caps / floors), and warningDismissed once reviewed.
const warnOpen = u => !!(u && u.warning) && !u.warningDismissed;
const warnStale = u => warnOpen(u) && u.warningLevel !== 'CHECK';
function warnBadge(u) {
  if (!u || !u.warning) return '';
  if (u.warningDismissed) return `<span class="badge MATCH" title="${esc(u.warning)}">warning reviewed</span>`;
  return u.warningLevel === 'CHECK' ? `<span class="badge CHECK" title="${esc(u.warning)}">check</span>` : `<span class="badge STALE" title="${esc(u.warning)}">possibly stale</span>`;
}
/** Warning box with the reason, its review and a "Review this warning…" button (type WARNING). */
function warningBox(job, feed, rawKey, keyTxt, u, extra) {
  const stale = u.warningLevel !== 'CHECK';
  const cls = u.warningDismissed ? 'infobox' : stale ? 'warnbox' : 'checkbox';
  const title = u.warningDismissed ? 'Warning reviewed.' : stale ? 'Possible stale data.' : 'Check:';
  return `<div class="${cls} small warnline" ${!u.warningDismissed && stale ? 'role="alert"' : ''}><b>${title}</b> ${esc(u.warning)}
    ${u.warningReview ? `<div>${annBadge(u.warningReview)} ${annText(u.warningReview)}</div>` : ''}
    ${extra || ''}
    <button type="button" class="btn small ghost" data-ann-warning="${esc(u.warningId)}" data-ann-feed="${esc(feed)}" data-ann-key="${esc(rawKey)}"
      data-ann-label="${esc(feedName(job, feed) + ' ' + keyTxt)}" ${annDisabled(job)}>Review this warning…</button></div>`;
}

/** Who ran it, when, with what version, template and exactly which input files (size, modified, SHA-256). */
function provenanceHtml(job) {
  const side = (s, label) => !s ? `<tr><td>${label}</td><td colspan="4" class="muted">not recorded</td></tr>` : `<tr><td>${label}</td>
    <td class="wrap"><b>${esc(s.fileName || '')}</b><div class="small muted mono breakall">${esc(s.location || s.ref || '')}</div></td>
    <td class="num">${s.bytes != null ? fmtBytes(s.bytes) : ''}</td><td class="nowrap small">${esc(s.modifiedAt ? fmtTime(s.modifiedAt) : '')}</td>
    <td class="mono small breakall" title="SHA-256 ${esc(s.sha256 || '')}">${s.sha256 ? esc(s.sha256.slice(0, 16)) + '…' : '<span class="muted">off</span>'}
      ${s.sha256 ? `<button type="button" class="btn link small" data-copy="${esc(s.sha256)}" aria-label="Copy SHA-256 of ${esc(s.fileName || '')}">copy</button>` : ''}</td></tr>`;
  return `<dl class="kv" style="margin:8px 0 10px"><dt>Run by</dt><dd>${esc(job.runBy || 'unknown')}</dd>
      <dt>Submitted</dt><dd>${esc(fmtTime(job.created))}</dd><dt>Started / finished</dt><dd>${esc(fmtTime(job.started))} → ${esc(fmtTime(job.finished))}</dd>
      <dt>App version</dt><dd>${esc(job.appVersion || '')}</dd>
      <dt>Template</dt><dd>${job.template ? `<a href="#/template/${encodeURIComponent(job.template)}">${esc(job.template)}</a> version ${esc(job.templateVersion)}` : '<span class="muted">none (ad-hoc setup)</span>'}</dd>
      <dt>Audit</dt><dd><a href="#/audit?job=${encodeURIComponent(job.id)}">Audit events of this run</a></dd></dl>
    ${job.feeds.map(f => `<h3 style="margin-top:10px">${esc(feedName(job, f.id))}</h3><div style="overflow-x:auto"><table class="prov"><thead><tr><th>Side</th><th>File and location</th><th class="num">Size</th><th>Modified</th><th>SHA-256</th></tr></thead>
      <tbody>${side(f.baseline, 'Baseline (A)')}${side(f.testrun, 'Test run (B)')}</tbody></table></div>`).join('')}`;
}

// ================================================================ feed view
const TABS = [['issues', 'All issues'], ['changed', 'Changed'], ['onlyA', 'Removed (only in A)'], ['onlyB', 'Added (only in B)'], ['equal', 'Unchanged'], ['all', 'All matched'], ['dups', 'Duplicate keys']];

function groupingsOf(job, feedId) {
  const f = feedOf(job, feedId), out = [];
  for (const l of job.links) {
    if (l.to === feedId && !sameCols(l.toColumns, f.keyColumns)) out.push({name: l.id, label: 'By ' + l.toColumns.join('+'), link: l, dir: 'down'});
    if (l.from === feedId && !sameCols(l.fromColumns, f.keyColumns)) out.push({name: l.id + '~from', label: 'By ' + l.fromColumns.join('+'), link: l, dir: 'up'});
  }
  return out;
}

function setView(patch, replace) {
  const node = {...CUR, view: {...CUR.view, ...patch}};
  const h = nodeHash(CUR.job, node, TRAIL);
  if (replace) { history.replaceState(null, '', h); CUR = node; loadGrid(JOBS[CUR.job]); } else location.hash = h;
}

let FV = null;   // feed view data: {sum, scope, rows, dupKeys, sel}

/** Scope of the current feed page as /summary, /rows, /explain body fields (all given scopes are intersected). */
function scopeBody(n = CUR) {
  const b = {feed: n.f};
  if (n.l && n.g && n.g.length) Object.assign(b, {link: n.l, dir: n.d || 'down', group: n.g});
  if (n.l2 && n.g2 && n.g2.length) Object.assign(b, {link2: n.l2, dir2: n.d2 || 'down', group2: n.g2});
  if (n.ks && n.ks.length) b.keys = n.ks;
  return b;
}
const isScoped = (n = CUR) => !!((n.l && n.g && n.g.length) || (n.l2 && n.g2 && n.g2.length) || (n.ks && n.ks.length));
const normKey = k => dispKey(k).replace(/\s*\|\s*/g, '|');

async function showFeed(job, seq) {
  const fid = CUR.f;
  const feed = feedOf(job, fid);
  if (!feed) throw new Error('No dataset ' + fid + ' in this reconciliation');
  const scope = scopeBody();
  const scoped = isScoped();
  const sum = await postJson(`/jobs/${job.id}/summary`, scope);
  if (seq !== renderSeq) return;
  const od = feed.status === 'ON_DEMAND' || sum.onDemand;
  const dq = sum.dataQuality || (feed.summary || {}).dataQuality;
  // duplicate keys (unique-key mode): flag them in the grid
  let dups = null;
  if (!sum.allowDuplicateKeys && dq && (+dq.duplicateKeysA || 0) + (+dq.duplicateKeysB || 0) > 0) {
    try { dups = await api(`/jobs/${job.id}/rows` + qs({feed: fid, tab: 'dups', size: 1000})); } catch { dups = null; }
  }
  if (seq !== renderSeq) return;
  FV = {sum, scope, dups, dupKeys: new Set(((dups && dups.rows) || []).map(r => normKey(r.key))), sel: new Set()};
  const v = CUR.view;
  const issues = (+sum.matchedWithDiffs || 0) + (+sum.onlyInA || 0) + (+sum.onlyInB || 0) + (+sum.duplicateEqualRows || 0);
  if (!v.tab) v.tab = issues ? 'issues' : 'all';
  const isRef = job.links.some(l => l.to === fid && isLookup(job, l));
  const groupings = groupingsOf(job, fid);
  const rv = sum.review || {};
  const fa = rv.feedAnnotation;
  const card = (label, val, tab, cls, title) => `<button type="button" class="card ${cls || ''} ${v.tab === tab ? 'on' : ''}" data-tab="${tab}" title="${esc(title || '')}">
      <div class="v">${typeof val === 'number' ? fmtInt(val) : esc(val)}</div><div class="l">${esc(label)}</div></button>`;
  const exportQ = {feed: fid, link: scope.link, dir: scope.dir, group: scope.group, link2: scope.link2, dir2: scope.dir2, group2: scope.group2,
    keys: scope.keys && scope.keys.length <= 300 ? scope.keys : null};
  app.innerHTML = `
    ${crumbs(job)}
    <div class="pagehead"><div><h1>${esc(scopeText(job, CUR))}${CUR.n && CUR.ks ? ` <span class="muted" style="font-weight:400">${esc(CUR.n)}</span>` : ''}
        <span class="badge ${od && !scoped ? 'ON_DEMAND' : sum.status}">${od && !scoped ? 'ON DEMAND' : esc(sum.status)}</span>
        ${dq && !scoped ? `<a href="#dq" class="badge DQ-${esc(dq.verdict)}" title="Data quality">data ${esc(dq.verdict.toLowerCase())}</a>` : ''}</h1>
      <div class="sub">Baseline <b>${esc(sum.baselineFile)}</b> vs test run <b>${esc(sum.testrunFile)}</b> · key ${esc(sum.keyColumns.join(' + '))}
        ${sum.allowDuplicateKeys ? ' · rows sharing a key are consolidated' : ''}${sum.elapsedMs ? ` · compared in ${fmtInt(sum.elapsedMs)} ms` : ''}</div></div>
      <div class="row" style="margin:0">
        ${scoped ? `<a class="btn ghost" href="${esc(hashFrom({v: 'feed', f: fid}))}">All ${esc(feedName(job, fid).toLowerCase())}</a>` : ''}
        ${isRef ? `<a class="btn ghost" href="${esc(hashFrom({v: 'impact', f: fid}))}">Reference data impact</a>` : ''}
        ${!scoped ? `<button type="button" class="btn ghost" data-ann-feed-all="${esc(fid)}" ${annDisabled(job)}>Review whole dataset…</button>` : ''}
        <a class="btn ghost" data-export="/jobs/${esc(job.id)}/export${esc(qs(exportQ))}" href="/api/jobs/${esc(job.id)}/export${qs(exportQ)}">Export to Excel</a>
      </div></div>
    ${od ? `<div class="infobox"><b>Diffed on demand.</b> ${esc(feedName(job, fid))} is only compared for the rows you drill into (or that a root-cause analysis needs).
      ${scoped ? 'The rows below were diffed just now.' : `So far ${plural(feed.diffedCount || sum.diffedCount || 0, 'key')} have been diffed; the counts below cover only those.`}</div>` : ''}
    ${fa ? `<div class="annline">${annBadge(fa)} Whole-dataset review: ${annText(fa)}</div>` : ''}
    ${job.feeds.length > 1 ? `<div class="panel tight">${lineageHtml(job, {compact: true, current: fid, hrefFor: f => hashFrom({v: 'feed', f: f.id})})}</div>` : ''}
    ${!scoped ? schemaBannerHtml(job, fid, rv.schema || [], {review: true}) : ''}
    ${notKeptNoticeHtml(job, [{id: fid, rv}])}
    ${schemaNote(sum)}
    <div class="cards">
      ${card('Rows A / B', fmtInt(sum.rowsA) + ' / ' + fmtInt(sum.rowsB), 'all', '', 'Rows in baseline / test run')}
      ${card('All issues', issues, 'issues', issues ? 'bad' : 'good', 'Changed, removed and added rows and duplicate keys in one list')}
      ${card('Changed', sum.matchedWithDiffs, 'changed', sum.matchedWithDiffs ? 'bad' : 'good', 'Keys in both runs with at least one difference')}
      ${card('Removed (only in A)', sum.onlyInA, 'onlyA', sum.onlyInA ? 'bad' : 'good')}
      ${card('Added (only in B)', sum.onlyInB, 'onlyB', sum.onlyInB ? 'bad' : 'good')}
      ${card('Unchanged', sum.matchedEqual, 'equal', 'good')}
      <button type="button" class="card ${rv.unexplained ? 'warn' : 'good'} ${v.tab === 'issues' && v.review === 'unexplained' ? 'on' : ''}" id="card-unexpl" data-tab="issues" data-review="unexplained" title="Rows with differences${+rv.schemaIssues ? ' and schema changes (see above)' : ''} whose review status is not expected or explained. Click to list the rows."><div class="v">${fmtInt(rv.unexplained || 0)}</div><div class="l">Unexplained of ${fmtInt(rv.rowsWithIssues || 0)}${+rv.schemaIssues ? ` <span class="small">(incl. ${plural(+rv.schemaIssues, 'schema change')})</span>` : ''}</div></button>
      ${!scoped ? card(sum.allowDuplicateKeys ? 'Keys with several rows A / B' : 'Duplicate keys A / B', fmtInt(sum.duplicateKeysA) + ' / ' + fmtInt(sum.duplicateKeysB), 'dups',
        (sum.duplicateKeysA + sum.duplicateKeysB) && !sum.allowDuplicateKeys ? 'bad' : '') : ''}
    </div>
    ${unexplainedDeltasHtml(rv)}
    <div class="${job.links.length ? 'grid-60' : ''}">
      <section class="panel" aria-labelledby="h-cols"><div class="panel-h"><h2 id="h-cols">Columns</h2>
        <label class="small"><input type="checkbox" id="allcols"> show unchanged columns</label></div>
        <div class="tablewrap" style="max-height:430px" id="coltable"></div>
        <p class="small muted">Totals are over ${scoped ? 'the rows in this scope' : 'all rows'} of each run; columns with rollup NONE (ratios, percentages) have no total. Click a column to list the rows where it differs, biggest change first.</p></section>
      ${job.links.length ? `<section class="panel" aria-labelledby="h-fwhy"><div class="panel-h"><h2 id="h-fwhy">Why did these rows change?</h2></div><div id="fwhy" class="narrow scrollpane"><div class="loading">Loading…</div></div></section>` : ''}
    </div>
    ${!scoped && dq ? `<section class="panel" id="dq" aria-labelledby="h-dq">${dqPanelHtml(job, sum, dq, dups)}</section>` : ''}
    <section class="panel" aria-labelledby="h-rows">
      <div class="tabs" role="tablist" aria-label="Rows to show" id="h-rows">
        ${TABS.filter(([t]) => t !== 'dups' || !scoped).map(([t, l]) => {
          const n = t === 'issues' ? issues : t === 'changed' ? sum.matchedWithDiffs : t === 'onlyA' ? sum.onlyInA : t === 'onlyB' ? sum.onlyInB : t === 'equal' ? sum.matchedEqual : t === 'all' ? sum.matchedKeys : null;
          return `<button type="button" role="tab" data-tab="${t}" class="${v.tab === t ? 'on' : ''}" aria-selected="${v.tab === t}">${esc(l)}${n != null ? ` <span class="muted">${fmtInt(n)}</span>` : ''}</button>`;
        }).join('')}
        ${!scoped ? groupings.map(g => `<button type="button" role="tab" data-tab="groups:${esc(g.name)}" class="${v.tab === 'groups:' + g.name ? 'on' : ''}" aria-selected="${v.tab === 'groups:' + g.name}">${esc(g.label)}</button>`).join('') : ''}
      </div>
      <div class="filters" id="filters"></div>
      <div id="bulk" class="bulk hide" role="region" aria-label="Selected rows"></div>
      <div id="grid"><div class="loading">Loading rows…</div></div>
    </section>`;
  requestAnimationFrame(() => drawLineageEdges(job));
  $$('[data-tab]').forEach(b => b.onclick = () => setView({tab: b.dataset.tab, page: 0, col: b.dataset.tab === v.tab ? v.col : '', q: b.dataset.tab === v.tab ? v.q : '', filter: '',
    review: b.dataset.review != null ? b.dataset.review : b.dataset.tab === v.tab ? v.review : ''}));
  bindAnnButtons(app, job, () => { invalidateJob(job.id); route(); });
  const fb = $('[data-ann-feed-all]');
  if (fb) fb.onclick = () => annotateDialog(job, {type: 'FEED', feed: fid, label: 'the whole ' + feedName(job, fid).toLowerCase() + ' dataset'}, () => { invalidateJob(job.id); route(); });
  // wide feeds: columns with most mismatches first (click a header to sort by it; again for file order)
  let csort = sum.columns.length > 30 ? 'mismatches' : '';
  let allShown = false;
  const renderCols = all => {
    allShown = all;
    const cols = sum.columns.filter(c => all || c.mismatches > 0 || (c.numeric && c.totalDiff != null && +c.totalDiff !== 0) || (+c.parseErrorsA || 0) + (+c.parseErrorsB || 0) > 0);
    if (csort === 'mismatches') cols.sort((a, b) => (+b.mismatches || 0) - (+a.mismatches || 0));
    else if (csort === 'change') cols.sort((a, b) => Math.abs(+b.totalDiff || 0) - Math.abs(+a.totalDiff || 0));
    else if (csort === 'column') cols.sort((a, b) => a.column.localeCompare(b.column));
    const anyPE = sum.columns.some(c => (+c.parseErrorsA || 0) + (+c.parseErrorsB || 0) > 0);
    const sh = (key, label, cls) => `<th class="sortable ${cls || ''} ${csort === key ? 'sorted' : ''}" data-csort="${key}" tabindex="0" aria-sort="${csort === key ? (key === 'column' ? 'ascending' : 'descending') : 'none'}" title="Click to sort${key === 'column' ? ' by name' : ' (largest first)'}; click again for file order">${label}${csort === key ? ' ▾' : ''}</th>`;
    $('#coltable').innerHTML = cols.length ? `<table id="coltab"><thead><tr>${sh('column', 'Column')}<th>Type</th>${sh('mismatches', 'Rows differing', 'num')}
      <th class="num">Total A</th><th class="num">Total B</th>${sh('change', 'Change', 'num')}<th class="num">%</th>${anyPE ? '<th class="num">Unparseable A / B</th>' : ''}</tr></thead><tbody>
      ${cols.map(c => { const t = tone(c.column, c.totalDiff); const pe = (+c.parseErrorsA || 0) + (+c.parseErrorsB || 0); const noTot = c.numeric && c.totalA == null;
        return `<tr class="clickable" data-col="${esc(c.column)}" tabindex="0" title="${esc(c.rule)}">
        <td><b>${esc(c.column)}</b></td><td class="small muted">${esc(String(c.type || (c.numeric ? 'NUMERIC' : 'TEXT')).toLowerCase())}</td>
        <td class="num ${c.mismatches ? 'worse' : ''}" title="${fmtN(c.matchPct, 2)}% of matched keys equal">${fmtInt(c.mismatches)}</td>
        ${noTot ? `<td class="num muted small" colspan="4" title="Rollup NONE: a total of this column means nothing (ratio / percentage)">no total</td>` : `
        <td class="num">${fmtN(c.totalA, 2)}${exclNote(c, 'A') ? '<br>' + exclNote(c, 'A') : ''}</td><td class="num">${fmtN(c.totalB, 2)}${exclNote(c, 'B') ? '<br>' + exclNote(c, 'B') : ''}</td>
        <td class="num ${t}">${c.totalDiff != null && +c.totalDiff !== 0 ? arrow(c.totalDiff) + ' ' + fmtD(c.totalDiff) : ''}</td><td class="num ${t}">${+c.totalDiff ? fmtP(c.totalDiffPct) : ''}</td>`}
        ${anyPE ? `<td class="num ${pe ? 'worse' : ''}">${pe ? fmtInt(c.parseErrorsA || 0) + ' / ' + fmtInt(c.parseErrorsB || 0) : ''}</td>` : ''}</tr>`; }).join('')}
      </tbody></table>` : '<div class="empty">All compared columns match.</div>';
    $$('#coltable th[data-csort]').forEach(th => {
      const f = () => { csort = csort === th.dataset.csort ? '' : th.dataset.csort; renderCols(allShown); };
      th.onclick = f; th.onkeydown = e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); f(); } };
    });
    $$('#coltable tr[data-col]').forEach(tr => {
      const goCol = () => { const c = sum.columns.find(x => x.column === tr.dataset.col); setView({tab: 'changed', col: c.mismatches ? c.column : '', sort: c.numeric ? c.column : v.sort, page: 0}); };
      tr.onclick = goCol; tr.onkeydown = e => { if (e.key === 'Enter') goCol(); };
    });
  };
  renderCols(false);
  $('#allcols').onchange = e => renderCols(e.target.checked);
  renderFilters(job, sum, groupings);
  loadGrid(job);
  if (job.links.length) feedWhy(job, fid, sum, seq).catch(e => { $('#fwhy').innerHTML = `<div class="empty">${esc(e.message)}</div>`; });
}

/** "Still unexplained: rwa +1.2M, ead …" for a review object with unexplainedDeltas. */
function unexplainedDeltasHtml(rv) {
  const ud = Object.entries((rv && rv.unexplainedDeltas) || {}).filter(([, x]) => +x !== 0).sort((a, b) => measureRank(a[0]) - measureRank(b[0]));
  if (!ud.length) return '';
  return `<div class="small unexpl-line"><b>Change still unexplained</b> (rows not reviewed as expected / explained):
    ${ud.slice(0, 8).map(([c, x]) => `<span class="chip">${esc(mName(c))} <span class="${tone(c, x)}">${esc(fmtD(x))}</span></span>`).join(' ')}</div>`;
}

const dqShort = dq => {
  const p = [];
  if (!dq) return '';
  const dk = (+dq.duplicateKeysA || 0) + (+dq.duplicateKeysB || 0);
  if (dk && !dq.duplicateKeysExpected) p.push(plural(dk, 'duplicate key'));
  if ((+dq.badRowsA || 0) + (+dq.badRowsB || 0)) p.push(plural((+dq.badRowsA || 0) + (+dq.badRowsB || 0), 'malformed row'));
  if ((+dq.parseErrorsA || 0) + (+dq.parseErrorsB || 0)) p.push(plural((+dq.parseErrorsA || 0) + (+dq.parseErrorsB || 0), 'unparseable value'));
  if ((+dq.blankKeysA || 0) + (+dq.blankKeysB || 0)) p.push(plural((+dq.blankKeysA || 0) + (+dq.blankKeysB || 0), 'blank key'));
  if ((dq.columnsMissingInTestRun || []).length) p.push(plural(dq.columnsMissingInTestRun.length, 'column') + ' missing from the test run (' + dq.columnsMissingInTestRun.join(', ') + ')');
  if ((dq.columnsNewInTestRun || []).length) p.push(plural(dq.columnsNewInTestRun.length, 'new column') + ' in the test run (' + dq.columnsNewInTestRun.join(', ') + ')');
  return p.join(', ');
};

/** Data quality of a whole feed: verdict, encodings, duplicates (with line numbers), malformed rows, blank keys, parse errors. */
function dqPanelHtml(job, sum, dq, dups) {
  const ab = (a, b) => `<td class="num ${+a ? 'worse' : ''}">${fmtInt(a || 0)}</td><td class="num ${+b ? 'worse' : ''}">${fmtInt(b || 0)}</td>`;
  const pe = Object.entries(dq.parseErrorsByColumn || {});
  const col = c => (sum.columns || []).find(x => x.column === c) || {};
  const samples = dq.parseErrorSamples || sum.parseErrorSamples || [];
  const bad = dq.badRows || sum.badRows || [];
  const sideTxt = s => /^(A|baseline)$/i.test(s) ? 'A' : /^(B|testrun)$/i.test(s) ? 'B' : s;
  return `<div class="panel-h"><h2 id="h-dq">Data quality <span class="badge DQ-${esc(dq.verdict)}">${esc(dq.verdict)}</span></h2>
      <span class="small muted">${dq.verdict === 'CLEAN' ? 'Nothing was dropped or guessed: every row was read and every value parsed.' : 'Check these before trusting the comparison: nothing is silently dropped, but these rows or values may compare differently than you expect.'}</span></div>
    <div class="grid2"><div><table class="dqt"><thead><tr><th>Check</th><th class="num">Baseline (A)</th><th class="num">Test run (B)</th></tr></thead><tbody>
      <tr><td>Encoding read as</td><td class="num">${esc(dq.encodingA || (sum.baselineFile && /\.xlsx?$/i.test(sum.baselineFile) ? 'Excel' : '–'))}</td><td class="num">${esc(dq.encodingB || (sum.testrunFile && /\.xlsx?$/i.test(sum.testrunFile) ? 'Excel' : '–'))}</td></tr>
      <tr><td>${dq.duplicateKeysExpected ? 'Keys with several rows (consolidated, expected)' : 'Duplicate keys (only the first row is compared)'}</td>${dq.duplicateKeysExpected ? `<td class="num">${fmtInt(dq.duplicateKeysA)}</td><td class="num">${fmtInt(dq.duplicateKeysB)}</td>` : ab(dq.duplicateKeysA, dq.duplicateKeysB)}</tr>
      <tr><td>Rows with the wrong number of fields</td>${ab(dq.badRowsA, dq.badRowsB)}</tr>
      <tr><td>Rows with a blank key</td>${ab(dq.blankKeysA, dq.blankKeysB)}</tr>
      <tr><td>Unparseable values</td>${ab(dq.parseErrorsA, dq.parseErrorsB)}</tr>
      ${(dq.columnsMissingInTestRun || []).length || (dq.columnsNewInTestRun || []).length ? `<tr><td>Columns in one file only (schema change)</td>
        <td class="num ${(dq.columnsMissingInTestRun || []).length ? 'worse' : ''}">${esc((dq.columnsMissingInTestRun || []).join(', ') || '0')}</td><td class="num">${esc((dq.columnsNewInTestRun || []).join(', ') || '0')}</td></tr>` : ''}
      </tbody></table>
      ${pe.length ? `<h3 style="margin-top:10px">Unparseable values by column</h3><table class="dqt"><thead><tr><th>Column</th><th>Type / rule</th><th class="num">A</th><th class="num">B</th></tr></thead><tbody>
        ${pe.map(([c, n]) => `<tr><td><b>${esc(c)}</b></td><td class="small muted">${esc(col(c).rule || col(c).type || '')}</td>${ab(n.A, n.B)}</tr>`).join('')}</tbody></table>
        <p class="small muted">A value that does not parse is never matched to a number or date: it equals only identical text. Fix the format settings of the column (decimal / thousands separator, date formats) or the source data.</p>` : ''}
    </div><div>
      ${dups && dups.rows && dups.rows.length ? `<h3>Duplicate keys</h3><div class="tablewrap" style="max-height:220px"><table class="dqt"><thead><tr><th>Side</th><th>Key</th><th class="num">Rows</th><th>Source lines</th></tr></thead><tbody>
        ${dups.rows.slice(0, 200).map(r => `<tr><td>${esc(sideTxt(r.side))}</td><td><a href="${esc(hashFrom({v: 'row', f: CUR.f, k: String(r.key).split('|').join(SEP)}))}">${esc(dispKey(r.key))}</a></td><td class="num">${fmtInt(r.count)}</td>
          <td class="small mono">${esc((r.lines || []).join(', '))}${r.count > (r.lines || []).length && (r.lines || []).length ? ' …' : ''}</td></tr>`).join('')}</tbody></table></div>
        ${dups.truncated ? '<p class="small muted">List capped.</p>' : ''}` : ''}
      ${samples.length ? `<h3 style="margin-top:10px">Sample unparseable values</h3><div class="tablewrap" style="max-height:220px"><table class="dqt"><thead><tr><th>Side</th><th>Column</th><th>Key</th><th class="num">Line</th><th>Value</th></tr></thead><tbody>
        ${samples.slice(0, 200).map(x => `<tr><td>${esc(sideTxt(x.side))}</td><td>${esc(x.column)}</td><td>${esc(x.key)}</td><td class="num">${x.line > 0 ? fmtInt(x.line) : ''}</td><td class="mono">${esc(x.value)}</td></tr>`).join('')}</tbody></table></div>` : ''}
      ${bad.length ? `<h3 style="margin-top:10px">Malformed rows</h3><div class="tablewrap" style="max-height:220px"><table class="dqt"><thead><tr><th>Side</th><th class="num">Line</th><th class="num">Fields</th><th class="num">Expected</th></tr></thead><tbody>
        ${bad.slice(0, 200).map(x => `<tr><td>${esc(sideTxt(x.side))}</td><td class="num">${fmtInt(x.line)}</td><td class="num">${fmtInt(x.fields)}</td><td class="num">${fmtInt(x.expected)}</td></tr>`).join('')}</tbody></table></div>`
        : (+dq.badRowsA || 0) + (+dq.badRowsB || 0) ? '<p class="small muted">Malformed rows are padded or cut to the header width and still compared. Line numbers are in the Excel export.</p>' : ''}
      ${dq.verdict === 'CLEAN' ? '<p class="small better">✓ No data quality issues.</p>' : ''}
    </div></div>`;
}

/** Picks the most useful explanation for the rows in this view. */
async function feedWhy(job, fid, sum, seq) {
  const el = $('#fwhy');
  const scoped = isScoped();
  const onlyLink = scoped && CUR.l && !CUR.l2 && !(CUR.ks && CUR.ks.length);
  const l = CUR.l ? linkOf(job, CUR.l) : null;
  const ownLinks = job.links.some(x => x.from === fid);
  if (onlyLink && CUR.d === 'down' && CUR.g.length === 1 && l && sameCols(l.fromColumns, feedOf(job, l.from).keyColumns)) {
    // e.g. trades of portfolio P001: explain that portfolio row through this link
    return whyBlock(el, job, {feed: l.from, key: CUR.g[0], label: feedName(job, l.from) + ' ' + dispKey(CUR.g[0]), req: {feed: l.from, key: CUR.g[0]}},
      {filter: x => x.link === l.id});
  }
  if (onlyLink && CUR.d === 'up' && CUR.g.length <= 3) {
    // e.g. trades that use collateral COL0005: what changed on that collateral, and did its users follow?
    const exps = await Promise.all(CUR.g.map(g => api(`/jobs/${job.id}/explain` + qs({feed: l.to, key: g})).catch(() => null)));
    if (seq !== renderSeq) return;
    el.innerHTML = exps.filter(Boolean).map(x => subjectSummary(job, l.to, x, true)).join('') || '<div class="empty">Nothing to explain.</div>';
    bindAnnButtons(el, job, () => { invalidateJob(job.id); route(); });
    return;
  }
  if (scoped && ownLinks) {
    // any other scope (several groups, keys, intersected links): explain exactly these rows through their own links
    return whyBlock(el, job, {feed: fid, key: null, label: scopeText(job, CUR), scopeLabel: 'these ' + feedName(job, fid).toLowerCase(), req: scopeBody()});
  }
  if (!scoped) {
    const inc = job.links.find(x => x.to === fid && !isLookup(job, x)) || job.links.find(x => x.to === fid);
    if (inc && !isLookup(job, inc)) {
      return whyBlock(el, job, {feed: inc.from, key: null, label: 'All rows', req: {feed: inc.from}}, {filter: x => x.link === inc.id});
    }
    if (ownLinks) return whyBlock(el, job, {feed: fid, key: null, label: 'All rows', req: {feed: fid}});
    if (inc) return whyBlock(el, job, {feed: inc.from, key: null, label: 'All rows', req: {feed: inc.from}}, {filter: x => x.link === inc.id});
  }
  el.innerHTML = '<div class="empty">Open a row to see why it changed.</div>';
}

/** Compact "what changed on this row, from where, and who uses it" (used for up-scopes and the impact view). */
function subjectSummary(job, feed, x, withTitle) {
  const key = dispKey(x.key);
  const raw = (x.key || []).join(SEP);
  const chains = (x.rootCauses || []);
  return `<div style="margin-bottom:10px">
    ${withTitle ? `<h3><a href="${esc(hashFrom({v: 'row', f: feed, k: raw}))}">${esc(feedName(job, feed))} ${esc(key)}</a> <span class="badge ${x.status}">${esc(statusTxt(x.status))}</span> ${annBadge(x.annotation)}</h3>` : ''}
    ${(x.changes || []).length ? `<div class="small">${changeList(x.changes, 8)}</div>` : ''}
    ${chains.length ? `<div class="small muted" style="margin-top:6px">Caused by:</div>${chains.slice(0, 3).map(ch => `<div class="chain">${ch.steps.map((s, j) => (j ? linkArrow('uses') : '') + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '', {annotate: false})).join('')}</div>`).join('')}` : ''}
    ${(x.usedBy || []).filter(u => u.warning).map(u => warningBox(job, feed, raw, key, u)).join('')}
  </div>`;
}

/** Schema changes of a feed from its review counts (summary.review.schema). */
const schemaItems = f => ((f.summary || {}).review || {}).schema || [];
/**
 * Banner for schema changes of one feed: compared columns missing from the test run (issues until reviewed) and new
 * columns (warnings, or issues when the feed counts them). opts.link: link the feed name; opts.review: review buttons.
 */
function schemaBannerHtml(job, fid, schema, opts = {}) {
  if (!schema || !schema.length) return '';
  const miss = schema.filter(x => x.change === 'MISSING_IN_TEST_RUN'), add = schema.filter(x => x.change !== 'MISSING_IN_TEST_RUN');
  const open = schema.filter(x => x.counted && !x.explained).length;
  const name = feedName(job, fid);
  const item = x => `<span class="chip schema-col">${esc(x.column)}</span>${annBadge(x.annotation)}${opts.review && (x.counted || !x.explained)
    ? ` <button type="button" class="btn small ghost" data-ann-schema="${esc(x.column)}" data-ann-feed="${esc(fid)}" data-ann-label="${esc(name + ' column ' + x.column)}" ${annDisabled(job)}>Review…</button>` : ''}`;
  return `<div class="${open ? 'warnbox' : 'checkbox small'} schema-banner" role="${open ? 'alert' : 'status'}" data-schema-feed="${esc(fid)}">
    <b>Schema change in ${opts.link ? `<a href="${esc(hashFrom({v: 'feed', f: fid}))}">${esc(name)}</a>` : esc(name)}.</b>
    ${miss.length ? `${miss.length === 1 ? 'A column' : plural(miss.length, 'column')} of the baseline ${miss.length === 1 ? 'is' : 'are'} <b>missing from the test run</b>: ${miss.map(item).join(' ')}.
      ${miss.length === 1 ? 'It was' : 'They were'} not compared, so differences in ${miss.length === 1 ? 'it' : 'them'} are unknown (a renamed column shows as one missing and one new column).` : ''}
    ${add.length ? `<div>${add.some(x => x.counted) ? 'New' : 'New (warning)'} in the test run: ${add.map(item).join(' ')}</div>` : ''}
    ${open ? `<div class="small">Each counts as an unexplained issue until it is reviewed: review it as <b>Expected</b> if the schema change is intended, or as a <b>Defect</b>.</div>` : ''}
  </div>`;
}

/**
 * Prominent notice for rows with differences the engine counted but did not keep (memory cap): they cannot be reviewed
 * row by row, count as unexplained until the whole dataset is reviewed, and the guidance to keep them next time.
 */
function notKeptNoticeHtml(job, items) {
  const list = items.filter(x => x.rv && +x.rv.rowsNotKept > 0);
  if (!list.length) return '';
  return `<div class="warnbox notkept" role="alert" id="notkept">${list.map(x => {
    const rv = x.rv, nk = +rv.rowsNotKept, all = +rv.rowsWithIssues - (+rv.schemaIssues || 0), un = +rv.notKeptUnexplained || 0;
    return `<div><b>${esc(feedName(job, x.id))}: ${fmtInt(nk)} of ${plural(all, 'row')} with issues ${nk === 1 ? 'is' : 'are'} not kept for row-level review (memory cap); counts and totals are exact.</b>
      ${un ? `They count as <b>unexplained</b> (they cannot be reviewed row by row): only a review of the whole dataset (<i>Review whole dataset…</i>) covers them.`
        : `They are covered by the review of the whole dataset (${esc((rv.feedAnnotation || {}).status || '')}).`}</div>`;
  }).join('')}
    <div class="small">To review them row by row, re-run on a bigger task (more heap, e.g. a 32 GB task), raise <code>recon.engine.detail-memory-fraction</code>, or mark the dataset <i>diff on demand</i> and drill into the part you need. In CI the run fails with <code>FAIL_TRUNCATED</code> unless the thresholds say <code>{"allowTruncated": true}</code>.</div></div>`;
}

function schemaNote(s) {
  const parts = [];
  if (s.columnsIgnored && s.columnsIgnored.length) parts.push('<span class="muted">Not compared:</span> ' + s.columnsIgnored.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.truncated && !(s.review && +s.review.rowsNotKept > 0)) parts.push(`<b>Detail rows were capped</b> at ${fmtInt(s.detailRowsKept || 0)} kept rows (counts, totals and column statistics are exact; any row can still be looked up in the source). ` +
    (s.detailRowBudget ? 'The cap came from the memory budget for this feed\'s width: give the server more heap or raise recon.engine.detail-memory-fraction.' : 'Raise recon.engine.max-detail-rows to keep more.'));
  if (s.groupsTotal > 200) parts.push(`<span class="muted">Scope has ${fmtInt(s.groupsTotal)} groups.</span>`);
  return parts.length ? `<div class="small" style="margin:-4px 0 10px">${parts.join(' &nbsp; ')}</div>` : '';
}

function renderFilters(job, sum, groupings) {
  const v = CUR.view, el = $('#filters');
  const sizeSel = `<label class="f">Rows per page<select id="f-size">${[25, 50, 100, 250, 500].map(n => `<option ${n === v.size ? 'selected' : ''}>${n}</option>`).join('')}</select></label>`;
  const search = `<label class="f">Search key or value<input type="text" id="f-search" value="${esc(v.q)}" placeholder="e.g. TRD0000123"></label>`;
  if (v.tab.startsWith('groups:')) {
    el.innerHTML = `${search}<label class="f">Show<select id="f-gf"><option value="">Groups with issues</option><option value="all" ${v.filter === 'all' ? 'selected' : ''}>All groups</option></select></label>
      <label class="f">Sort<select id="f-gs"><option value="">by name</option><option value="issues" ${v.sort === 'issues' ? 'selected' : ''}>most issues first</option><option value="rows" ${v.sort === 'rows' ? 'selected' : ''}>largest first</option></select></label>${sizeSel}`;
    $('#f-gf').onchange = e => setView({filter: e.target.value, page: 0});
    $('#f-gs').onchange = e => setView({sort: e.target.value, page: 0});
  } else if (v.tab === 'dups') {
    el.innerHTML = '';
  } else {
    const compare = ['changed', 'all', 'equal', 'issues'].includes(v.tab);
    el.innerHTML = `${search}
      ${['changed', 'all'].includes(v.tab) ? `<label class="f">Column differs<select id="f-col"><option value="">any column</option>
        ${sum.columns.filter(c => c.mismatches > 0).map(c => `<option ${c.column === v.col ? 'selected' : ''}>${esc(c.column)}</option>`).join('')}</select></label>` : ''}
      ${compare ? `<label class="f">Sort by<select id="f-sort"><option value="">key order</option>
        ${sum.columns.map(c => `<option value="${esc(c.column)}" ${c.column === v.sort ? 'selected' : ''}>${c.numeric ? 'biggest change in ' : ''}${esc(c.column)}</option>`).join('')}</select></label>` : ''}
      ${v.tab !== 'equal' ? `<label class="f">Review status<select id="f-review">${[['', 'any'], ['unexplained', 'unexplained (not expected / explained)'], ['UNREVIEWED', 'not reviewed'],
        ['EXPECTED', 'expected'], ['EXPLAINED', 'explained'], ['DEFECT', 'defect'], ['OPEN', 'open']].map(([k, l]) => `<option value="${k}" ${k === (v.review || '') ? 'selected' : ''}>${l}</option>`).join('')}</select></label>` : ''}
      <label class="small" style="align-self:center"><input type="checkbox" id="f-cols" ${v.cols === 'all' ? 'checked' : ''}> show unchanged columns</label>
      ${sizeSel}`;
    if ($('#f-col')) $('#f-col').onchange = e => setView({col: e.target.value, page: 0});
    if ($('#f-sort')) $('#f-sort').onchange = e => setView({sort: e.target.value, page: 0});
    if ($('#f-review')) $('#f-review').onchange = e => setView({review: e.target.value, page: 0});
    if ($('#f-cols')) $('#f-cols').onchange = e => setView({cols: e.target.checked ? 'all' : ''}, true);
  }
  const s = $('#f-search');
  if (s) { let t; s.oninput = () => { clearTimeout(t); t = setTimeout(() => setView({q: s.value, page: 0}, true), 350); }; }
  const z = $('#f-size');
  if (z) z.onchange = e => setView({size: +e.target.value, page: 0});
}

async function loadGrid(job) {
  const v = CUR.view, g = $('#grid');
  if (!g) return;
  const seq = renderSeq;
  const base = {...FV.scope, page: v.page, size: v.size, search: v.q || null, review: v.review || null};
  let q;
  if (v.tab.startsWith('groups:')) q = {feed: CUR.f, tab: 'groups', grouping: v.tab.slice(7), filter: v.filter === 'all' ? 'all' : 'diffs', sort: v.sort || null, page: v.page, size: v.size, search: v.q || null};
  else if (v.tab === 'changed') q = {...base, tab: 'compare', filter: 'diffs', column: v.col || null, sort: v.sort || null};
  else if (v.tab === 'all') q = {...base, tab: 'compare', filter: 'all', column: v.col || null, sort: v.sort || null};
  else if (v.tab === 'equal') q = {...base, tab: 'compare', filter: 'equal', sort: v.sort || null};
  else if (v.tab === 'issues') q = {...base, tab: 'issues', sort: v.sort || null};
  else q = {...base, tab: v.tab};
  let d;
  try { d = await postJson(`/jobs/${job.id}/rows`, q); } catch (e) { g.innerHTML = `<div class="empty">${esc(e.message)}</div>`; return; }
  if (seq !== renderSeq) return;
  FV.rows = d;
  FV.sel.clear();
  if (v.tab.startsWith('groups:')) g.innerHTML = groupsTable(job, d, v.tab.slice(7));
  else if (v.tab === 'dups') g.innerHTML = dupsTable(d);
  else { g.innerHTML = gridTable(job, d); stickKeys($('table.grid', g)); }
  if (v.tab !== 'dups') g.insertAdjacentHTML('beforeend', pager(d));
  if ($('#f-colset', g)) $('#f-colset', g).onchange = e => setView({cols: e.target.value}, true);
  if ($('#f-cf', g)) {
    let t; const cf = $('#f-cf', g);
    if (FV.cfFocus) { FV.cfFocus = false; cf.focus(); cf.setSelectionRange(cf.value.length, cf.value.length); }
    cf.oninput = () => { clearTimeout(t); t = setTimeout(() => { FV.cfFocus = true; setView({cf: cf.value}, true); }, 400); };
  }
  renderBulk(job);
  $$('[data-page]', g).forEach(b => b.onclick = () => setView({page: +b.dataset.page}));
  $$('th[data-sort]', g).forEach(th => {
    const f = () => setView({sort: th.dataset.sort === v.sort ? '' : th.dataset.sort, page: 0});
    th.onclick = f; th.onkeydown = e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); f(); } };
  });
  $$('[data-go]', g).forEach(b => b.onclick = e => { e.stopPropagation(); location.hash = b.dataset.go; });
  $$('tr[data-row]', g).forEach(tr => {
    tr.onclick = e => { if (!e.target.closest('a,button,input,label')) location.hash = tr.dataset.row; };
    tr.onkeydown = e => { if (e.key === 'Enter' && e.target === tr) location.hash = tr.dataset.row; };
  });
  $$('input[data-selk]', g).forEach(cb => cb.onchange = () => { cb.checked ? FV.sel.add(cb.dataset.selk) : FV.sel.delete(cb.dataset.selk); renderBulk(job); });
  const all = $('#selall', g);
  if (all) all.onchange = () => { $$('input[data-selk]', g).forEach(cb => { cb.checked = all.checked; all.checked ? FV.sel.add(cb.dataset.selk) : FV.sel.delete(cb.dataset.selk); }); renderBulk(job); };
}

/** Bulk review bar: selected rows, or every row in this view (up to 10,000). */
function renderBulk(job) {
  const el = $('#bulk');
  if (!el) return;
  const d = FV.rows;
  const reviewable = d && d.rows && ['issues', 'changed', 'onlyA', 'onlyB'].includes(CUR.view.tab) && d.total > 0;
  if (!reviewable || !can('ANALYST')) { el.classList.add('hide'); return; }
  el.classList.remove('hide');
  const n = FV.sel.size;
  el.innerHTML = `<span class="small">${n ? `<b>${plural(n, 'row')}</b> selected` : 'Tick rows to review several at once, or'}</span>
    <button type="button" class="btn small" id="bulk-sel" ${n ? '' : 'disabled'} ${annDisabled(job)}>Review selected…</button>
    <button type="button" class="btn small ghost" id="bulk-all" ${d.total > 10000 ? 'disabled title="More than 10,000 rows: narrow the view first"' : ''} ${annDisabled(job)}>Review all ${plural(d.total, 'row')} in this view…</button>
    ${n ? '<button type="button" class="btn link small" id="bulk-clear">Clear selection</button>' : ''}
    ${FV.sum && FV.sum.review && +FV.sum.review.notKeptUnexplained ? `<span class="small warnc" id="bulk-notkept">${fmtInt(+FV.sum.review.notKeptUnexplained)} more ${+FV.sum.review.notKeptUnexplained === 1 ? 'row was' : 'rows were'} not kept for row-level review and ${+FV.sum.review.notKeptUnexplained === 1 ? 'is' : 'are'} not in this list: only <i>Review whole dataset…</i> covers them.</span>` : ''}`;
  const done = () => { invalidateJob(job.id); route(); };
  const fname = feedName(job, CUR.f).toLowerCase();
  $('#bulk-sel').onclick = () => annotateDialog(job, {type: 'ROW', feed: CUR.f, keys: [...FV.sel], label: plural(FV.sel.size, 'selected ' + fname + ' row')}, done);
  $('#bulk-all').onclick = async () => {
    try {
      const keys = await allKeysOfView(job);
      annotateDialog(job, {type: 'ROW', feed: CUR.f, keys, label: plural(keys.length, fname + ' row') + ' in this view'}, done);
    } catch (e) { toast(e.message, true); }
  };
  if ($('#bulk-clear')) $('#bulk-clear').onclick = () => { FV.sel.clear(); $$('input[data-selk]').forEach(c => c.checked = false); const a = $('#selall'); if (a) a.checked = false; renderBulk(job); };
}

/** Raw keys of every row in the current grid view (paged at 1000). */
async function allKeysOfView(job) {
  const v = CUR.view;
  const tab = v.tab === 'changed' ? 'compare' : v.tab;
  const keys = [];
  for (let page = 0; page < 10; page++) {
    const d = await postJson(`/jobs/${job.id}/rows`, {...FV.scope, tab, filter: v.tab === 'changed' ? 'diffs' : null, column: v.col || null, search: v.q || null, review: v.review || null, page, size: 1000});
    d.rows.forEach(r => keys.push(r.rawKey));
    if (keys.length >= d.total || !d.rows.length) break;
  }
  return keys;
}

function drillButtons(job, r) {
  const links = r.links || [];
  if (!links.length) return '<span class="muted small">–</span>';
  return `<div class="drills">${links.map(lk => {
    const down = lk.direction === 'down';
    const disp = (lk.display || []).map(dispKey);
    const pending = lk.diffed === false;
    const n = lk.issues ? (lk.rowsA <= 1 && lk.rowsB <= 1 ? 'changed' : lk.issues + ' with issues') : '';
    const node = {v: 'feed', f: lk.feed, l: lk.link, d: lk.direction, g: lk.groups, n, view: {tab: lk.issues || pending ? '' : 'all'}};
    const fname = feedName(job, lk.feed);
    const single = pending ? disp.length === 1 : (lk.rowsA <= 1 && lk.rowsB <= 1);
    const what = single && disp.length === 1 ? disp[0] : pending ? plural(disp.length, 'value') : fmtInt(Math.max(lk.rowsA, lk.rowsB)) + ' rows';
    const title = `${lk.label || ''}${lk.label ? ': ' : ''}${fname} ${disp.join(', ')}` + (pending ? ' · not diffed yet: compared when you open it'
      : ` · rows A ${fmtInt(lk.rowsA)} / B ${fmtInt(lk.rowsB)}${lk.issues ? ' · ' + lk.issues + ' with issues' : ' · all match'}`);
    return `<button type="button" class="drillbtn ${down ? '' : 'up'} ${pending ? 'pending' : ''}" data-go="${esc(hashFrom(node))}" title="${esc(title)}" aria-label="${esc((down ? 'Drill down to ' : 'Drill up to ') + title)}">
      ${down ? '' : '▴ '}${esc(fname)} ${esc(what)}${pending ? ' · <span class="od">diff on drill</span>' : lk.issues ? ` · <span class="iss">${single ? 'changed' : fmtInt(lk.issues) + ' changed'}</span>` : ''}${down ? ' ▸' : ''}</button>`;
  }).join('')}</div>`;
}

function cellHtml(c, col) {
  const numeric = col.numeric, cls = numeric ? 'num' : '';
  if (!c.m) {
    if (c.a === c.b || c.b == null) return `<td class="${cls}">${esc(numeric ? fmtN(c.a) : c.a)}</td>`;
    return `<td class="${cls}">${esc(numeric ? fmtN(c.a) : c.a)}<div class="within" title="Different text but equal under the column rule (tolerance, format, value map)">≈ ${esc(numeric ? fmtN(c.b) : c.b)}</div></td>`;
  }
  const sa = toSet(c.a), sb = toSet(c.b);
  if (sa.length > 1 || sb.length > 1) {
    const minus = sa.filter(x => !sb.includes(x)), plus = sb.filter(x => !sa.includes(x));
    return `<td class="cell cell-diff wrap" style="min-width:180px" title="Set of values across rows sharing the key, baseline → test run">
      <span class="a">${esc(c.a)}</span><span class="arrow">→</span><span class="b">${esc(c.b)}</span>
      <span class="d">${minus.length ? '<span class="worse">− ' + esc(minus.join('; ')) + '</span> ' : ''}${plus.length ? '<span class="neutral">+ ' + esc(plus.join('; ')) + '</span>' : ''}</span></td>`;
  }
  const t = tone(col.name, c.d);
  return `<td class="cell cell-diff ${cls}" title="baseline → test run"><span class="a">${esc(numeric ? fmtN(c.a) : c.a) || '<i>blank</i>'}</span><span class="arrow">→</span><span class="b">${esc(numeric ? fmtN(c.b) : c.b) || '<i>blank</i>'}</span>
    ${c.d != null ? `<span class="d ${t}">${arrow(c.d)} ${esc(fmtD(c.d))}${c.p != null ? ` (${esc(fmtP(c.p))})` : ''}</span>` : ''}</td>`;
}
function toSet(v) {
  if (v == null) return [];
  return v.startsWith('{') && v.endsWith('}') ? v.slice(1, -1).split('; ') : [v];
}
const statusTxt = s => ({DIFF: 'changed', MATCH: 'same', EQUAL: 'same', ONLY_A: 'removed', ONLY_B: 'added', DUPLICATE: 'duplicate key'}[s] || s);

/** Value of a compare column in a one-sided row (row values follow that side's headers). */
function sideValue(d, r, name) {
  const hdr = r.side === 'A' ? d.headersA : r.side === 'B' ? d.headersB : (d.headers || d.headersA || []);
  const i = (hdr || []).indexOf(name);
  return i < 0 ? null : (r.row || [])[i];
}

/** One grid for every row kind: matched rows show A → B per cell; removed / added rows show their one side. */
function gridTable(job, d) {
  if (!d.rows.length) return `<div class="empty">No rows${CUR.view.q ? ' match the search' : ''}.</div>`;
  const v = CUR.view;
  const pick = gridColumns(d, v);
  const idx = pick.idx;
  const selectable = can('ANALYST') && ['issues', 'changed', 'onlyA', 'onlyB'].includes(v.tab) && !jobLocked(job);
  const sideCell = (r, c) => {
    const x = sideValue(d, r, c.name);
    if (x == null) return `<td class="muted small">–</td>`;
    const txt = c.numeric ? fmtN(x) : x;
    return `<td class="${c.numeric ? 'num' : ''} side-${r.side}" title="${r.side === 'A' ? 'Baseline only (removed in test run)' : 'Test run only (added)'}">${r.side === 'A' ? `<span class="a">${esc(txt)}</span>` : `<b>${esc(txt)}</b>`}</td>`;
  };
  const changedOf = r => r.cells ? d.columns.map((c, i) => r.cells[i] && r.cells[i].m ? c.name : null).filter(Boolean) : [];
  const changedHtml = r => {
    const ch = changedOf(r);
    if (!r.cells) return '<td class="muted small">–</td>';
    if (!ch.length) return '<td class="muted small">none</td>';
    return `<td class="changedcols small" title="${esc(ch.join(', '))}">${ch.slice(0, 4).map(c => `<span class="chip">${esc(c)}</span>`).join('')}${ch.length > 4 ? ` <span class="muted">+${ch.length - 4}</span>` : ''}</td>`;
  };
  return `${pick.note}<div class="tablewrap"><table class="grid" aria-label="Rows, baseline to test run"><thead><tr>
      ${selectable ? `<th class="selc stk"><input type="checkbox" id="selall" aria-label="Select all rows on this page"></th>` : ''}
      ${d.keyColumns.map(k => `<th class="stk">${esc(k)}</th>`).join('')}
      <th>Status</th><th>Review</th><th title="Columns that differ on this row">Changed columns</th><th>Linked data</th>
      ${idx.map(i => { const c = d.columns[i]; return `<th class="${c.numeric ? 'num sortable' : 'sortable'} ${v.sort === c.name ? 'sorted' : ''}" data-sort="${esc(c.name)}" tabindex="0" title="${esc(c.rule)}. Click to sort${c.numeric ? ' by biggest change' : ''}." aria-sort="${v.sort === c.name ? 'descending' : 'none'}">${esc(c.name)}${v.sort === c.name ? ' ▾' : ''}</th>`; }).join('')}</tr></thead><tbody>
    ${d.rows.map(r => {
      const dup = r.status !== 'DUPLICATE' && (r.duplicate || (FV.dupKeys && FV.dupKeys.size && FV.dupKeys.has(normKey(r.key))));
      const href = hashFrom({v: 'row', f: CUR.f, k: r.rawKey});
      return `<tr class="clickable ${r.side ? 'onesided' : ''}" tabindex="0" data-row="${esc(href)}">
      ${selectable ? `<td class="selc stk"><input type="checkbox" data-selk="${esc(r.rawKey)}" aria-label="Select ${esc(dispKey(r.key))}"></td>` : ''}
      ${r.key.map(k => `<td class="key stk">${esc(k) || '<i class="muted">blank</i>'}</td>`).join('')}
      <td class="nowrap"><span class="badge ${r.status}">${statusTxt(r.status)}</span>${dup ? ' <span class="badge DUPLICATE" title="This key has several rows in the source; only the first was compared">duplicate</span>' : ''}
        ${r.status === 'DIFF' ? ` <button type="button" class="whybtn" data-go="${esc(href)}">Why?</button>` : ''}</td>
      <td>${annBadge(r.annotation) || '<span class="muted small">–</span>'}</td>
      ${changedHtml(r)}
      <td>${drillButtons(job, r)}</td>
      ${idx.map(i => r.cells ? cellHtml(r.cells[i], d.columns[i]) : sideCell(r, d.columns[i])).join('')}</tr>`;
    }).join('')}
    </tbody></table></div>${d.truncated ? '<p class="muted small">Detail rows were capped (memory cap): rows not kept are not listed here; counts above are exact.</p>' : ''}`;
}

/** Wide feeds: at most this many value columns in the grid by default (the most-mismatched ones that differ here). */
const GRID_COL_CAP = 30;

/**
 * Value columns to show in the grid. v.cols: '' = columns that differ in the rows on this page, the GRID_COL_CAP with
 * most mismatches first (plus the sort column); 'diff' = every column that differs here; 'all' = every column. v.cf
 * filters by name. Returns {idx, note} with a note and controls when columns were left out.
 */
function gridColumns(d, v) {
  let idx = d.columns.map((c, i) => i);
  const mism = new Map(((FV.sum && FV.sum.columns) || []).map(c => [c.column, +c.mismatches || 0]));
  const diffRows = d.rows.filter(r => r.cells);
  let differing = idx;
  if (v.tab !== 'equal' && diffRows.length) {
    differing = idx.filter(i => diffRows.some(r => r.cells[i] && r.cells[i].m) || d.columns[i].name === v.sort);
    if (!differing.length) differing = idx;
  }
  if (v.cols !== 'all' && v.tab !== 'equal') idx = differing;
  if (v.cf) { const q = v.cf.toLowerCase(); idx = idx.filter(i => d.columns[i].name.toLowerCase().includes(q)); }
  const before = idx.length;
  if (!v.cols && !v.cf && idx.length > GRID_COL_CAP) {
    const ranked = [...idx].sort((a, b) => (d.columns[b].name === v.sort) - (d.columns[a].name === v.sort)
      || (mism.get(d.columns[b].name) || 0) - (mism.get(d.columns[a].name) || 0) || a - b);
    const keep = new Set(ranked.slice(0, GRID_COL_CAP));
    idx = idx.filter(i => keep.has(i));
  }
  const capped = idx.length < before;
  const note = d.columns.length > GRID_COL_CAP || v.cf || capped ? `<div class="row center small colpick" id="colpick" style="margin:0 0 6px">
      <span>${capped ? `Showing the <b>${fmtInt(idx.length)}</b> of ${fmtInt(before)} differing columns with most mismatches.` : `Showing ${fmtInt(idx.length)} of ${fmtInt(d.columns.length)} columns.`}</span>
      <label class="f inline">Columns <select id="f-colset">
        <option value="" ${!v.cols ? 'selected' : ''}>differing here, top ${GRID_COL_CAP} by mismatches</option>
        <option value="diff" ${v.cols === 'diff' ? 'selected' : ''}>all differing here (${fmtInt(differing.length)})</option>
        <option value="all" ${v.cols === 'all' ? 'selected' : ''}>all columns (${fmtInt(d.columns.length)})</option></select></label>
      <label class="f inline">Column name <input type="text" id="f-cf" value="${esc(v.cf || '')}" placeholder="filter" size="12"></label></div>` : '';
  return {idx, note};
}

/** Key columns (and the select box) stay visible while the grid scrolls sideways: sticky with cumulative offsets. */
function stickKeys(table) {
  if (!table) return;
  const hs = $$('thead th.stk', table);
  let left = 0;
  const lefts = hs.map(th => { const l = left; left += th.offsetWidth; return l; });
  hs.forEach((th, i) => { th.style.left = lefts[i] + 'px'; });
  $$('tbody tr', table).forEach(tr => $$('td.stk', tr).forEach((td, i) => { td.style.left = (lefts[i] || 0) + 'px'; }));
  if (hs.length) hs[hs.length - 1].classList.add('stk-last');
  $$('tbody tr', table).forEach(tr => { const c = $$('td.stk', tr); if (c.length) c[c.length - 1].classList.add('stk-last'); });
}

function groupsTable(job, d, grouping) {
  if (!d.rows.length) return '<div class="empty">No groups with issues.</div>';
  const g = groupingsOf(job, CUR.f).find(x => x.name === grouping);
  return `<div class="tablewrap"><table><thead><tr><th>${esc((d.groupColumns || []).join(' + '))}</th><th class="num">Rows A</th><th class="num">Rows B</th>
    <th class="num">Matched</th><th class="num">Changed</th><th class="num">Removed</th><th class="num">Added</th><th></th></tr></thead><tbody>
    ${d.rows.map(r => {
      const node = g ? {v: 'feed', f: CUR.f, l: g.link.id, d: g.dir, g: [r.group], n: (r.withDiffs + r.onlyA + r.onlyB) ? (r.withDiffs + r.onlyA + r.onlyB) + ' with issues' : ''} : null;
      return `<tr class="clickable" tabindex="0" ${node ? `data-row="${esc(hashFrom(node))}"` : ''}><td class="key">${esc(r.display)}</td><td class="num">${fmtInt(r.rowsA)}</td><td class="num">${fmtInt(r.rowsB)}</td>
      <td class="num">${fmtInt(r.matched)}</td><td class="num ${r.withDiffs ? 'worse' : ''}">${fmtInt(r.withDiffs)}</td>
      <td class="num ${r.onlyA ? 'worse' : ''}">${fmtInt(r.onlyA)}</td><td class="num ${r.onlyB ? 'worse' : ''}">${fmtInt(r.onlyB)}</td>
      <td>${node ? `<a href="${esc(hashFrom(node))}">Open ▸</a>` : ''}</td></tr>`; }).join('')}</tbody></table></div>`;
}

function dupsTable(d) {
  if (!d.rows.length) return '<div class="empty">No duplicate keys.</div>';
  return `<div class="tablewrap"><table><thead><tr><th>Side</th><th>Key</th><th class="num">Rows with this key</th><th>Source lines</th></tr></thead><tbody>
    ${d.rows.map(r => `<tr><td>${esc(/^(A|baseline)$/i.test(r.side) ? 'Baseline (A)' : /^(B|testrun)$/i.test(r.side) ? 'Test run (B)' : r.side)}</td><td>${esc(dispKey(r.key))}</td><td class="num">${fmtInt(r.count)}</td>
      <td class="small mono">${esc((r.lines || []).join(', '))}</td></tr>`).join('')}</tbody></table></div>
    <p class="muted small">${FV.sum.allowDuplicateKeys ? 'These keys have several rows; they were consolidated into one row per key before comparing.' : 'Only the first row of a duplicated key is compared (flagged "duplicate" in the grid). Tick "Key is not unique" on the dataset to consolidate them instead.'}</p>`;
}

function pager(d) {
  const pages = Math.max(1, Math.ceil(d.total / d.size));
  if (pages <= 1) return `<div class="pager muted small">${plural(d.total, 'row')}</div>`;
  return `<nav class="pager" aria-label="Pages"><button type="button" class="btn small ghost" data-page="0" ${d.page === 0 ? 'disabled' : ''}>« First</button>
    <button type="button" class="btn small ghost" data-page="${d.page - 1}" ${d.page === 0 ? 'disabled' : ''}>‹ Previous</button>
    <span class="small">Page ${fmtInt(d.page + 1)} of ${fmtInt(pages)} · ${plural(d.total, 'row')}</span>
    <button type="button" class="btn small ghost" data-page="${d.page + 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Next ›</button>
    <button type="button" class="btn small ghost" data-page="${pages - 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Last »</button></nav>`;
}

// ================================================================ row detail: what changed and why
async function showRow(job, seq) {
  const fid = CUR.f, key = CUR.k;
  const fname = feedName(job, fid);
  const [rowRes, exp] = await Promise.all([
    api(`/jobs/${job.id}/row` + qs({feed: fid, key})).catch(e => (e.status === 404 ? null : Promise.reject(e))),
    api(`/jobs/${job.id}/explain` + qs({feed: fid, key})).catch(() => ({links: [], changes: []}))]);
  if (seq !== renderSeq) return;
  const r = rowRes && rowRes.row;
  const status = r ? r.status : (exp.status === 'EQUAL' ? 'MATCH' : exp.status || 'MATCH');
  const keyCols = (rowRes && rowRes.keyColumns) || (feedOf(job, fid) || {}).keyColumns || [];
  const keyVals = (r && r.key) || exp.key || String(key).split(SEP);
  const changes = (r && r.changes) || exp.changes || [];
  const rootCauses = exp.rootCauses || [];
  const chainLinks = (exp.links || []).filter(le => { const l = linkOf(job, le.link); return l && !isLookup(job, l); });
  const usedBy = exp.usedBy || [];
  const warnings = usedBy.filter(u => u.warning);
  const ann = (r && r.annotation) || exp.annotation;
  const hasIssue = status !== 'MATCH';
  const subjStep = {feed: fid, feedName: feedOf(job, fid).name, key: dispKey(keyVals), rawKey: key, status: exp.status, changes};
  let headline = '';
  if (status === 'ONLY_A') headline = `This ${esc(fname.toLowerCase())} row is in the baseline but missing from the test run.`;
  else if (status === 'ONLY_B') headline = `This ${esc(fname.toLowerCase())} row is new in the test run.`;
  else if (status === 'MATCH') headline = `This row is the same in both runs.`;
  else if (exp.cause && exp.cause.kind === 'MIXED') {
    const rc = exp.cause.rootChanges || [];
    headline = `${plural(changes.length, 'field')} changed for two reasons: reference data (${rc.map(x => `<b>${esc(rootChangeTxt(job, x))}</b>`).join(' and ')})
      <b>and</b> its own inputs (${esc((exp.cause.ownInputColumns || []).join(', '))}). The change is not split between them.
      To explain it, review the root cause${rc.length > 1 ? 's' : ''} and the own change, or review this row.`;
  } else if (rootCauses.length) {
    const roots = [...new Map(rootCauses.map(ch => { const s = ch.steps[ch.steps.length - 1]; return [s.feed + SEP + s.rawKey, s]; })).values()];
    headline = `${plural(changes.length, 'field')} changed. Traced to ${roots.map(s => `<b>${esc(feedName(job, s.feed))} ${esc(s.key)}</b> (${esc((s.changes || []).map(c => c.column).join(', ') || statusTxt(s.status))})`).join(' and ')}.`;
  } else if (exp.cause && exp.cause.kind === 'LINKED_CHANGE') {
    const ld = exp.cause.linkedDrivers || [];
    headline = `${plural(changes.length, 'field')} changed, explained by the linked <b>${esc(exp.cause.linkedFeedName || feedName(job, exp.cause.linkedFeed))}</b> rows
      (not by an own change of this row)${ld.length ? ': ' + ld.slice(0, 3).map(d => `<b>${esc(d.label)}</b>${d.sharePct != null ? ` (${esc(fmtN(d.sharePct, 1))}%)` : ''}`).join(', ') + (ld.length > 3 ? ', …' : '') : ''}.
      ${(exp.cause.otherChangedColumns || []).length ? `Also changed on this row (columns the linked rows do not have): ${esc(exp.cause.otherChangedColumns.join(', '))}. ` : ''}See below.`;
  } else if (chainLinks.some(le => le.drivers && le.drivers.length)) {
    headline = `${plural(changes.length, 'field')} changed. See below how the linked ${chainLinks.map(le => esc(feedName(job, le.feed).toLowerCase())).join(', ')} explain it.`;
  } else if (changes.length && (exp.unaffectedBy || []).length) {
    headline = `${plural(changes.length, 'field')} changed because of this row's own inputs${exp.cause && exp.cause.ownInputColumns ? ` (<b>${esc(exp.cause.ownInputColumns.join(', '))}</b>)` : ''}.
      Linked reference data changed too, but the columns that depend on it did not move, so it is <b>not</b> the cause:
      ${exp.unaffectedBy.map(u => `<a href="${esc(hashFrom({v: 'row', f: u.feed, k: u.rawKey}))}">${esc(feedName(job, u.feed))} ${esc(dispKey(u.key))}</a>
        (${esc(rootChangeTxt(job, u).replace(/^[^:]*: ?/, ''))}; dependent column${(u.dependentColumns || []).length === 1 ? '' : 's'} ${esc((u.dependentColumns || []).join(', ') || 'unknown')} unchanged)`).join('; ')}.`;
  } else if (changes.length) headline = `${plural(changes.length, 'field')} changed, and none of the reference data it uses changed: the change comes from this row's own inputs or calculation${exp.cause && exp.cause.ownInputColumns && exp.cause.ownInputColumns.length ? ` (<b>${esc(exp.cause.ownInputColumns.join(', '))}</b>)` : ''}.`;
  const isDup = (r && r.duplicate) || (FV && FV.dupKeys && FV.dupKeys.has(normKey(keyVals)));

  app.innerHTML = `
    ${crumbs(job)}
    <div class="pagehead"><div><h1>${esc(fname)} ${esc(dispKey(keyVals))} <span class="badge ${status}">${statusTxt(status)}</span> ${annBadge(ann)}${isDup ? ' <span class="badge DUPLICATE">duplicate key</span>' : ''}</h1>
      <div class="sub">${keyCols.map((k, i) => `${esc(k)} = <b>${esc(keyVals[i])}</b>`).join(' · ')}</div></div>
      <div class="row" style="margin:0">
        ${hasIssue && r ? `<button type="button" class="btn" id="annrow" ${annDisabled(job)}>Review this row…</button>` : ''}
        <button type="button" class="btn ghost" id="srcbtn" aria-expanded="false" aria-controls="srcpanel">Show full source rows (A / B)</button>
        <a class="btn ghost" href="${esc(hashFrom({v: 'feed', f: fid, view: {tab: status === 'ONLY_A' ? 'onlyA' : status === 'ONLY_B' ? 'onlyB' : status === 'MATCH' ? 'equal' : 'changed', q: keyVals[0]}}))}">Show in ${esc(fname.toLowerCase())} grid</a></div></div>
    ${!r && !exp.status ? `<div class="warnbox">This key is not among the stored rows of ${esc(fname.toLowerCase())}${(feedOf(job, fid) || {}).status === 'ON_DEMAND' ? '' : ' (it may be equal in both runs and not kept, or not exist)'}. You can still look up the source rows.</div>` : ''}
    ${ann ? `<div class="annline">${annBadge(ann)} ${annText(ann)} <button type="button" class="btn link small" id="annhist">History</button></div>` : ''}
    ${warnings.map(u => warningBox(job, fid, key, dispKey(keyVals), u,
      `<a href="${esc(hashFrom({v: 'feed', f: u.feed, l: u.link, d: u.direction, g: u.groups, view: {tab: 'all'}}))}">See the ${fmtInt(u.rowsA)} ${esc(feedName(job, u.feed).toLowerCase())} rows</a>`)).join('')}
    ${headline ? `<div class="infobox">${headline}</div>` : ''}
    <section class="panel hide" id="srcpanel" aria-labelledby="h-src"><div class="panel-h"><h2 id="h-src">Source rows</h2>
      <span class="small muted">Every column as read from the input files, including columns that are not compared.</span></div><div id="src"></div></section>
    <div class="grid-60">
      <section class="panel" aria-labelledby="h-chg"><div class="panel-h"><h2 id="h-chg">${status === 'DIFF' ? 'What changed' : 'Values'}</h2>
        ${r && r.cells ? '<label class="small"><input type="checkbox" id="allf"> show all fields</label>' : ''}</div>
        <div id="fields"></div></section>
      <section class="panel" aria-labelledby="h-lnk"><div class="panel-h"><h2 id="h-lnk">Linked data</h2></div>
        <p class="small muted">Follow a link to see the related rows and their differences. A row can link to several datasets: pick the one to follow.</p>
        ${r ? linkList(job, r) : '<div class="small muted">Links are not available for this row.</div>'}
        ${usedBy.length ? `<h3 style="margin-top:14px">Used by</h3>${usedBy.map(u => `<div class="small" style="margin-bottom:6px">
          <a href="${esc(hashFrom({v: 'feed', f: u.feed, l: u.link, d: u.direction, g: u.groups, view: {tab: u.issues ? '' : 'all'}}))}">${plural(Math.max(u.rowsA || 0, u.rowsB || 0), feedName(job, u.feed).toLowerCase() + ' row')}</a>
          (${esc(u.label || '')}), <span class="${u.changedReferencing ? 'worse' : ''}">${fmtInt(u.changedReferencing)} changed</span>
          ${warnBadge(u)}
          <div>${(u.samples || []).slice(0, 12).map(s => `<a class="chip" href="${esc(hashFrom({v: 'row', f: u.feed, k: s.key.join(SEP)}))}" title="${esc(s.status)}">${esc(dispKey(s.key))}${s.status !== 'EQUAL' ? ' •' : ''}</a>`).join('')}</div></div>`).join('')}` : ''}
      </section>
    </div>
    ${status !== 'MATCH' ? `<section class="panel" aria-labelledby="h-rc"><div class="panel-h"><h2 id="h-rc">Why did it change?</h2></div>
      ${rootCauses.length ? `<h3>Changed reference data this row uses</h3>
        <p class="small muted">Each path starts at this row and follows its links to the reference row that changed (highlighted). Review a root cause once and every row it explains is covered.</p>
        ${rootCauses.map(ch => `<div class="chain">${stepBox(job, subjStep, 'subject')}${ch.steps.map((s, j) => linkArrow(linkLabel(job, j ? ch.steps[j - 1].feed : fid, s.feed)) + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '')).join('')}</div>`).join('')}` : ''}
      ${chainLinks.length ? `<h3 style="margin-top:12px">Explained by linked rows</h3><div id="rwhy"></div>` : ''}
      <div id="upstream"></div>
      ${!rootCauses.length && !chainLinks.length ? `<div class="empty">${status !== 'DIFF' ? 'Nothing to trace for a row that exists on one side only. Check the linked data on the right.'
        : (exp.unaffectedBy || []).length ? `Linked reference data changed (${exp.unaffectedBy.map(u => esc(feedName(job, u.feed) + ' ' + dispKey(u.key))).join(', ')}), but the columns of this row that depend on it did not move, so it is not the cause.
          The difference comes from the row itself (its own inputs${exp.cause && (exp.cause.ownInputColumns || []).length ? ': ' + esc(exp.cause.ownInputColumns.join(', ')) : ''}, or its calculation).`
        : `No linked dataset of this row changed. The difference comes from the row itself (its own inputs${exp.cause && (exp.cause.ownInputColumns || []).length ? ': ' + esc(exp.cause.ownInputColumns.join(', ')) : ''}, or its calculation).`}</div>` : ''}
    </section>` : ''}`;
  const refresh = () => { invalidateJob(job.id); route(); };
  bindAnnButtons(app, job, refresh);
  if ($('#annrow')) $('#annrow').onclick = () => annotateDialog(job, {type: 'ROW', feed: fid, key, label: fname.toLowerCase() + ' ' + dispKey(keyVals)}, refresh);
  if ($('#annhist')) $('#annhist').onclick = () => annotationHistory(job, {feed: fid, key, label: fname + ' ' + dispKey(keyVals)});
  $('#srcbtn').onclick = () => toggleSource(job, fid, key, rowRes);
  const renderFields = all => {
    const el = $('#fields');
    if (r && r.cells) {
      const rows = rowRes.columns.map((c, i) => ({c, cell: r.cells[i]})).filter(x => all || x.cell.m);
      el.innerHTML = rows.length ? `<table><thead><tr><th>Field</th><th class="num">Baseline (A)</th><th class="num">Test run (B)</th><th class="num">Change</th><th class="num">%</th><th>Rule</th></tr></thead><tbody>
        ${rows.map(({c, cell}) => { const t = tone(c.name, cell.d); return `<tr><td><b>${esc(c.name)}</b></td>
          <td class="${c.numeric ? 'num' : ''}">${esc(c.numeric ? fmtN(cell.a) : cell.a)}</td>
          <td class="${c.numeric ? 'num' : ''} ${cell.m ? 'cell-diff' : ''}"><b>${esc(c.numeric ? fmtN(cell.b) : cell.b)}</b></td>
          <td class="num ${t}">${cell.d != null ? arrow(cell.d) + ' ' + esc(fmtD(cell.d)) : cell.m ? 'changed' : (cell.a !== cell.b ? '<span class="within">equal under the rule</span>' : '')}</td>
          <td class="num ${t}">${cell.p != null ? esc(fmtP(cell.p)) : ''}</td><td class="small muted">${esc(c.rule)}</td></tr>`; }).join('')}
        </tbody></table>` : '<div class="empty">No field differs.</div>';
    } else if (r && r.row) {
      const hdr = rowRes.headers || (r.side === 'A' ? rowRes.headersA : rowRes.headersB) || [];
      el.innerHTML = `<p class="small muted">${r.side === 'A' ? 'Values in the baseline (A); there is no matching row in the test run.' : 'Values in the test run (B); there is no matching row in the baseline.'}</p>
        <dl class="kv">${r.row.map((x, i) => `<dt>${esc(hdr[i] || 'column ' + (i + 1))}</dt><dd class="${isNum(x) ? 'tnum' : ''}">${esc(isNum(x) && !/_id$|date|_ts$/i.test(hdr[i] || '') ? fmtN(x) : x)}</dd>`).join('')}</dl>`;
    } else if (changes.length) {
      el.innerHTML = `<div class="small">${changeList(changes, 50)}</div>`;
    } else el.innerHTML = '<div class="empty">Row details are not stored for this key. Use "Show full source rows".</div>';
  };
  renderFields(false);
  upstreamEffect(job, fid, exp, seq);
  if ($('#allf')) $('#allf').onchange = e => renderFields(e.target.checked);
  if (chainLinks.length) whyBlock($('#rwhy'), job, {feed: fid, key, label: fname + ' ' + dispKey(keyVals), req: {feed: fid, key}},
    {explain: {...exp, links: chainLinks}, openFirst: true, filter: le => chainLinks.some(c => c.link === le.link)});
}

/** Side-by-side source rows A and B (all columns, including ignored ones), from GET /source. */
async function toggleSource(job, fid, key, rowRes) {
  const panel = $('#srcpanel'), btn = $('#srcbtn');
  const show = panel.classList.contains('hide');
  panel.classList.toggle('hide', !show);
  btn.setAttribute('aria-expanded', String(show));
  btn.textContent = show ? 'Hide source rows' : 'Show full source rows (A / B)';
  if (!show || $('#src').dataset.loaded) return;
  $('#src').innerHTML = '<div class="loading">Reading the source files…</div>';
  const [a, b] = await Promise.all(['A', 'B'].map(side => api(`/jobs/${job.id}/source` + qs({feed: fid, key, side})).catch(e => ({found: false, error: e.message}))));
  const ign = new Set(((feedOf(job, fid) || {}).summary || {}).columnsIgnored || []);
  const keyCols = new Set((rowRes && rowRes.keyColumns) || []);
  const changed = new Set(((rowRes && rowRes.row && rowRes.row.changes) || []).map(c => c.column));
  const hdr = [];
  for (const x of [a, b]) for (const h of (x.headers || [])) if (!hdr.includes(h)) hdr.push(h);
  const val = (x, h) => { if (!x.found) return null; const i = (x.headers || []).indexOf(h); return i < 0 ? undefined : (x.row || [])[i]; };
  const meta = (x, label) => `<div class="small"><b>${label}</b>: ${x.found ? `${esc(x.file || '')} <span class="muted">${x.count > 1 ? '· ' + plural(x.count, 'row') + ' with this key (first shown)' : ''} · read from ${esc(x.source || '')}</span>`
    : `<span class="muted">${esc(x.error || 'no row with this key')}</span>`}</div>`;
  $('#src').dataset.loaded = '1';
  $('#src').innerHTML = `${meta(a, 'Baseline (A)')}${meta(b, 'Test run (B)')}
    <div class="tablewrap" style="max-height:520px;margin-top:8px"><table class="srct"><thead><tr><th>Column</th><th>Baseline (A)</th><th>Test run (B)</th><th>Note</th></tr></thead><tbody>
    ${hdr.map(h => { const va = val(a, h), vb = val(b, h); const diff = a.found && b.found && va !== vb;
      return `<tr class="${changed.has(h) ? 'chg' : ''}"><td><b>${esc(h)}</b></td><td class="mono">${va === undefined ? '<span class="muted">(no column)</span>' : va == null ? '' : esc(va)}</td>
        <td class="mono ${diff ? 'cell-diff' : ''}">${vb === undefined ? '<span class="muted">(no column)</span>' : vb == null ? '' : esc(vb)}</td>
        <td class="small muted">${keyCols.has(h) ? 'key' : ign.has(h) ? 'not compared' : changed.has(h) ? '<span class="worse">difference</span>' : diff ? 'equal under the rule' : ''}</td></tr>`; }).join('')}
    </tbody></table></div>`;
}

/** How much this row moves the aggregate rows it rolls up into (e.g. a trade's share of its portfolio's RWA change). */
async function upstreamEffect(job, fid, exp, seq) {
  const ups = (exp.usedBy || []).filter(u => { const l = linkOf(job, u.link); return l && !isLookup(job, l) && u.groups && u.groups.length === 1; });
  if (!ups.length || exp.status === 'EQUAL') return;
  const parts = [];
  for (const u of ups) {
    let px;
    try { px = await api(`/jobs/${job.id}/explain` + qs({feed: u.feed, key: u.groups[0]})); } catch { continue; }
    if (seq !== renderSeq) return;
    const le = (px.links || []).find(x => x.link === u.link);
    const rec = le && le.reconciliation;
    if (!rec) continue;
    const m = rec.column, own = exp.deltas && exp.deltas[m] != null ? +exp.deltas[m] : null;
    const pd = +rec.parentDelta || 0;
    parts.push(`<div class="chain">${stepBox(job, {feed: fid, feedName: feedOf(job, fid).name, key: dispKey(exp.key), rawKey: CUR.k, status: exp.status, changes: []}, 'subject')}
      ${linkArrow('rolls up into')}
      <div class="step"><div class="f">${esc(feedName(job, u.feed))}</div><a class="key" href="${esc(hashFrom({v: 'row', f: u.feed, k: u.groups[0]}))}">${esc(dispKey(u.groups[0]))}</a>
        <div class="ch"><span class="muted">${esc(m)}</span> <b class="${tone(m, pd)}">${fmtD(pd)}</b> in total${own != null && pd ? `; this row ${fmtD(own)} (<b>${fmtN(100 * own / pd, 1)}%</b> of it)` : ''}</div></div></div>`);
  }
  const el = $('#upstream');
  if (el && parts.length) el.innerHTML = `<h3 style="margin-top:12px">Effect on the rows it rolls up into</h3>${parts.join('')}`;
}

function linkLabel(job, from, to) {
  const l = job.links.find(x => x.from === from && x.to === to);
  return l ? (l.fromColumns.join('+')) : 'uses';
}

function linkList(job, r) {
  const links = r.links || [];
  if (!links.length) return '<div class="small muted">This dataset has no links.</div>';
  return `<table><tbody>${links.map(lk => {
    const pending = lk.diffed === false;
    const node = {v: 'feed', f: lk.feed, l: lk.link, d: lk.direction, g: lk.groups, n: lk.issues ? (lk.rowsA <= 1 && lk.rowsB <= 1 ? 'changed' : lk.issues + ' with issues') : '', view: {tab: lk.issues || pending ? '' : 'all'}};
    const disp = (lk.display || []).map(dispKey);
    const single = pending ? disp.length === 1 : lk.rowsA <= 1 && lk.rowsB <= 1 && disp.length === 1;
    const rowHref = single ? hashFrom({v: 'row', f: lk.feed, k: lk.groups[0]}) : null;
    return `<tr><td>${lk.direction === 'down' ? '▸' : '▴'}</td>
      <td class="wrap"><b>${esc(lk.label || feedName(job, lk.feed))}</b><div class="small muted">${esc(feedName(job, lk.feed))} ${esc(disp.slice(0, 4).join(', '))}${disp.length > 4 ? ' …' : ''}</div></td>
      <td class="num small">${single || pending ? '' : `${fmtInt(lk.rowsA)} / ${fmtInt(lk.rowsB)} rows`}</td>
      <td class="small ${pending ? 'muted' : lk.issues ? 'worse' : 'better'}">${pending ? '<span class="od">diff on drill</span>' : lk.issues ? (single ? 'changed' : fmtInt(lk.issues) + ' with issues') : 'all match'}</td>
      <td class="nowrap">${single && (lk.issues || pending) ? `<a class="btn small ghost" href="${esc(rowHref)}">${pending ? 'Diff and explain' : 'Why?'}</a> ` : ''}<a class="btn small" href="${esc(hashFrom(node))}">Open</a></td></tr>`;
  }).join('')}</tbody></table>`;
}

// ================================================================ reference data impact
async function showImpact(job, seq) {
  const fid = CUR.f, fname = feedName(job, fid);
  const rows = await api(`/jobs/${job.id}/impact` + qs({feed: fid, limit: 1000}));
  if (seq !== renderSeq) return;
  const users = [...new Set(job.links.filter(l => l.to === fid).map(l => feedName(job, l.from).toLowerCase()))];
  const isStale = r => (r.usedBy || []).some(warnStale);
  const isCheck = r => !isStale(r) && (r.usedBy || []).some(warnOpen);
  const isDismissed = r => (r.usedBy || []).some(u => u.warning && u.warningDismissed) && !(r.usedBy || []).some(warnOpen);
  const nStale = rows.filter(isStale).length;
  const totalRefs = rows.reduce((a, r) => a + (+r.referencingRows || 0), 0);
  const totalChanged = rows.reduce((a, r) => a + (+r.referencingChanged || 0), 0);
  let filter = nStale ? '' : '', search = '';
  app.innerHTML = `
    ${crumbs(job)}
    <div class="pagehead"><div><h1>Impact of ${esc(fname.toLowerCase())} changes</h1>
      <div class="sub">Every ${esc(fname.toLowerCase())} row that changed, ranked by how many ${esc(users.join(' / ') || 'rows')} use it, and whether those rows changed too.</div></div>
      <div class="row" style="margin:0"><a class="btn ghost" href="${esc(hashFrom({v: 'feed', f: fid}))}">${esc(fname)} differences</a></div></div>
    <div class="cards">
      <div class="card ${rows.length ? 'bad' : 'good'}"><div class="v">${fmtInt(rows.length)}</div><div class="l">${esc(fname)} rows changed, removed or added</div></div>
      <div class="card"><div class="v">${fmtInt(totalRefs)}</div><div class="l">Rows that use them</div></div>
      <div class="card"><div class="v">${fmtInt(totalChanged)}</div><div class="l">of which changed in the test run</div></div>
      <div class="card ${nStale ? 'bad' : 'good'}"><div class="v">${fmtInt(nStale)}</div><div class="l">Possibly stale: own change, users did not change</div></div>
      ${rows.some(isCheck) ? `<div class="card"><div class="v">${fmtInt(rows.filter(isCheck).length)}</div><div class="l">To check: changed via upstream data, users did not move</div></div>` : ''}
    </div>
    ${nStale ? `<div class="warnbox"><b>${plural(nStale, fname.toLowerCase() + ' row')} changed but nothing that uses ${nStale === 1 ? 'it' : 'them'} changed.</b>
      If the change should affect exposures or RWA, the dependent rows were probably not recalculated in the test run.</div>` : ''}
    <section class="panel">
      <div class="filters">
        <label class="f">Show<select id="i-f"><option value="">All changed rows</option><option value="stale">Possibly stale only</option><option value="check">Lower-priority checks</option><option value="used">Used by changed rows</option></select></label>
        <label class="f">Search<input type="text" id="i-q" placeholder="key or column"></label>
      </div>
      <div id="itable"></div>
    </section>`;
  const render = () => {
    const list = rows.filter(r => (!filter || (filter === 'stale' ? isStale(r) : filter === 'check' ? isCheck(r) : +r.referencingChanged > 0))
      && (!search || JSON.stringify([r.key, (r.changes || []).map(c => c.column)]).toLowerCase().includes(search)));
    $('#itable').innerHTML = list.length ? `<div class="tablewrap"><table><thead><tr><th>${esc(fname)}</th><th>Status</th><th>What changed</th>
      <th class="num">Used by</th><th class="num">Of which changed</th><th>Check</th><th></th></tr></thead><tbody>
      ${list.map(r => {
        const st = isStale(r);
        const u0 = (r.usedBy || [])[0];
        const usersNode = u0 ? {v: 'feed', f: u0.feed, l: u0.link, d: u0.direction, g: u0.groups, view: {tab: 'all'}} : null;
        const rowHref = hashFrom({v: 'row', f: fid, k: r.rawKey});
        return `<tr class="clickable" tabindex="0" data-row="${esc(rowHref)}"><td class="key"><a href="${esc(rowHref)}">${esc(dispKey(r.key))}</a></td>
          <td><span class="badge ${r.status}">${statusTxt(r.status === 'EQUAL' ? 'MATCH' : r.status)}</span></td>
          <td class="wrap small" style="min-width:260px">${r.status === 'DIFF' ? changeList(r.changes, 4) : ''}</td>
          <td class="num">${(r.usedBy || []).map(u => `${fmtInt(u.rowsA)} <span class="muted small">${esc(feedName(job, u.feed).toLowerCase())}</span>`).join('<br>')}</td>
          <td class="num ${r.referencingChanged ? '' : 'muted'}">${fmtInt(r.referencingChanged)}</td>
          <td>${st ? '<span class="badge STALE">possibly stale</span>' : isCheck(r) ? '<span class="badge CHECK" title="Changed only because of upstream reference data; users did not move (caps / floors?)">check</span>' : isDismissed(r) ? '<span class="badge MATCH">warning reviewed</span>' : +r.referencingRows === 0 ? '<span class="muted small">not used</span>' : '<span class="badge MATCH">users changed</span>'}</td>
          <td class="nowrap">${usersNode ? `<a class="btn small ghost" href="${esc(hashFrom(usersNode))}">Rows using it</a>` : ''}
            ${(r.usedBy || []).filter(warnOpen).slice(0, 1).map(u => `<button type="button" class="btn small ghost" data-ann-warning="${esc(u.warningId)}" data-ann-feed="${esc(fid)}" data-ann-key="${esc(r.rawKey)}" data-ann-label="${esc(fname + ' ' + dispKey(r.key))}" ${annDisabled(job)}>Review warning…</button>`).join('')}</td></tr>`;
      }).join('')}</tbody></table></div>` : '<div class="empty">Nothing to show.</div>';
    $$('#itable tr[data-row]').forEach(tr => tr.onclick = e => { if (!e.target.closest('a,button')) location.hash = tr.dataset.row; });
    bindAnnButtons($('#itable'), job, () => { invalidateJob(job.id); route(); });
  };
  $('#i-f').onchange = e => { filter = e.target.value; render(); };
  let t; $('#i-q').oninput = e => { clearTimeout(t); t = setTimeout(() => { search = e.target.value.toLowerCase(); render(); }, 200); };
  render();
}

