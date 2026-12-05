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
  return (n > 0 ? '+' : n < 0 ? '−' : '') + Math.abs(n).toLocaleString(LOCALE, {maximumFractionDigits: 2}) + '%';
}
function pctOf(d, base) { return isNum(d) && isNum(base) && +base !== 0 ? 100 * d / Math.abs(base) : null; }
const pretty = s => { if (!s) return ''; const t = String(s).replace(/_/g, ' '); return t.charAt(0).toUpperCase() + t.slice(1); };
const dispKey = k => k == null ? '' : Array.isArray(k) ? k.join(' | ') : String(k).split(SEP).join(' | ');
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

// ---------------------------------------------------------------- api
async function api(path, opts = {}) {
  const res = await fetch('/api' + path, opts);
  const txt = await res.text();
  let body = null;
  try { body = txt ? JSON.parse(txt) : null; } catch { body = txt; }
  if (!res.ok) throw new Error((body && body.error) || (typeof body === 'string' && body) || res.statusText);
  return body;
}
const postJson = (path, obj) => api(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(obj)});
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

function parseHash() {
  const h = location.hash || '#/history';
  const qi = h.indexOf('?');
  const path = (qi < 0 ? h : h.slice(0, qi)).replace(/^#\/?/, '').split('/').map(decodeURIComponent);
  const q = new URLSearchParams(qi < 0 ? '' : h.slice(qi + 1));
  return {path, q};
}

function readTrail(q) {
  try { const t = JSON.parse(q.get('t') || '[]'); return Array.isArray(t) ? t : []; } catch { return []; }
}

function sameNode(a, b) {
  return a && b && a.v === b.v && a.f === b.f && (a.k || '') === (b.k || '') && (a.l || '') === (b.l || '')
    && (a.d || '') === (b.d || '') && (a.g || []).join(SEP) === (b.g || []).join(SEP);
}

function slimNode(n) {
  const c = {v: n.v, f: n.f};
  if (n.l) { c.l = n.l; c.d = n.d; c.g = n.g; }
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
  return base + '/feed/' + encodeURIComponent(node.f) + qs({link: node.l, dir: node.l ? node.d : null, g: node.l ? node.g : null,
    n: node.n, tab: v.tab, filter: v.filter, col: v.col, q: v.q, sort: v.sort, page: v.page || null, size: v.size !== 50 ? v.size : null, cols: v.cols, t});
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
  const {path, q} = parseHash();
  const top = path[0] || 'history';
  $$('nav a').forEach(a => a.classList.toggle('on', a.getAttribute('href') === '#/' + top || (top === 'job' && a.id === 'nav-history')
    || (top === 'edit' && a.id === 'nav-new')));
  CUR = null; TRAIL = [];
  window.scrollTo(0, 0);
  if (top === 'job' && path[1]) {
    const jobId = path[1], view = path[2] || 'overview';
    TRAIL = readTrail(q);
    if (view === 'feed') {
      CUR = {job: jobId, v: 'feed', f: path[3], l: q.get('link') || null, d: q.get('dir') || 'down', g: q.getAll('g'), n: q.get('n') || '',
        view: {tab: q.get('tab') || '', filter: q.get('filter') || '', col: q.get('col') || '', q: q.get('q') || '', sort: q.get('sort') || '',
          page: +(q.get('page') || 0), size: +(q.get('size') || 50), cols: q.get('cols') || ''}};
      if (!CUR.l) { CUR.g = []; CUR.d = null; }
      return withJob(jobId, showFeed);
    }
    if (view === 'row') { CUR = {job: jobId, v: 'row', f: path[3], k: q.get('k'), m: q.get('m') || null}; return withJob(jobId, showRow); }
    if (view === 'impact') { CUR = {job: jobId, v: 'impact', f: path[3]}; return withJob(jobId, showImpact); }
    CUR = {job: jobId, v: 'overview'};
    return withJob(jobId, showOverview);
  }
  if (top === 'feeds') return showFeeds();
  if (top === 'new') return showSetup(null);
  if (top === 'edit' && path[1]) return showSetup(path[1]);
  return showHistory();
}

async function withJob(id, fn) {
  const seq = renderSeq;
  let j;
  try { j = await loadJob(id); } catch (e) { app.innerHTML = `<div class="panel">Could not load reconciliation ${esc(id)}: ${esc(e.message)} <a href="#/history">Back to the list</a></div>`; return; }
  if (seq !== renderSeq) return;
  if (j.status !== 'DONE') return showProgress(j);
  app.innerHTML = '<div class="loading">Loading…</div>';
  try { await fn(j, seq); } catch (e) { if (seq === renderSeq) app.innerHTML = `<div class="panel"><b>Could not show this view.</b> ${esc(e.message)}</div>`; console.error(e); }
}

function showProgress(j) {
  app.innerHTML = `<div class="pagehead"><div><h1>${esc(j.name)} <span class="badge ${j.status}">${j.status}</span></h1>
      <div class="sub">${esc(j.message || '')}</div></div></div>
    <div class="panel">${j.error ? `<div class="warnbox"><b>The reconciliation failed:</b> ${esc(j.error)}</div><p><a class="btn" href="#/edit/${esc(j.id)}">Fix the setup and re-run</a></p>` : '<p>Running. This page refreshes by itself.</p>'}
    <div class="log" aria-label="Run log">${esc((j.log || []).join('\n'))}</div></div>`;
  if (j.status !== 'FAILED') pollTimer = setTimeout(async () => { delete JOBS[j.id]; route(); }, 1000);
}

// ---------------------------------------------------------------- breadcrumbs
function scopeText(job, n) {
  const fn = feedName(job, n.f);
  if (!n.l || !n.g || !n.g.length) return fn;
  const l = linkOf(job, n.l);
  const cols = l ? (n.d === 'up' ? l.fromColumns : l.toColumns) : [];
  const g = n.g.map(dispKey);
  const gs = g.length > 3 ? g.slice(0, 3).join(', ') + ' +' + (g.length - 3) + ' more' : g.join(', ');
  if (sameCols(cols, (feedOf(job, n.f) || {}).keyColumns)) return fn + ' ' + gs;
  return fn + ' where ' + cols.join('+') + ' = ' + gs;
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
      const changed = s.matchedWithDiffs || 0, rem = s.onlyInA || 0, add = s.onlyInB || 0;
      return `<${opts.static ? 'div' : 'a'} class="node ${s.status || f.status || ''} ${cur === f.id ? 'cur' : ''}" data-node="${esc(f.id)}"
          ${opts.static ? '' : `href="${esc(opts.hrefFor ? opts.hrefFor(f) : '#')}"`} aria-label="${esc(feedName(job, f.id))}: ${s.status === 'MATCH' ? 'matches' : `${changed} changed, ${rem} removed, ${add} added`}">
        <div class="t"><span>${esc(feedName(job, f.id))}</span><span class="badge ${s.status || f.status}">${s.status || f.status || ''}</span></div>
        <div class="k">key ${esc((f.keyColumns || []).join(' + '))}</div>
        <div class="s"><span>Rows A / B</span><span>${fmtInt(s.rowsA)} / ${fmtInt(s.rowsB)}</span>
          <span>Changed</span><span class="${changed ? 'worse' : ''}">${fmtInt(changed)}</span>
          <span>Removed / added</span><span class="${rem + add ? 'worse' : ''}">${fmtInt(rem)} / ${fmtInt(add)}</span></div></${opts.static ? 'div' : 'a'}>`;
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

function stepBox(job, st, cls = '') {
  const status = st.status === 'ONLY_A' ? '<span class="badge ONLY_A">removed in test run</span>' : st.status === 'ONLY_B' ? '<span class="badge ONLY_B">new in test run</span>' : '';
  return `<div class="step ${cls}"><div class="f">${esc(st.feedName ? pretty(st.feedName) : feedName(job, st.feed))}</div>
    <a class="key" href="${esc(hashFrom({v: 'row', f: st.feed, k: st.rawKey}))}" title="Why did this change?">${esc(st.key)}</a> ${status}
    <div class="ch">${changeList(st.changes)}</div></div>`;
}
const linkArrow = txt => `<div class="link-arrow" aria-hidden="true"><b>→</b>${esc(txt || '')}</div>`;

/** Short headline for a driver: the root cause(s), and where it came through. */
function driverHeadline(job, d, childName) {
  if (d.kind === 'REFERENCE_CHANGE' && d.chains && d.chains.length) {
    const roots = new Map(), via = new Map();
    for (const ch of d.chains) {
      const r = ch.steps[ch.steps.length - 1];
      roots.set(r.feed + SEP + r.rawKey, r);
      ch.steps.slice(0, -1).forEach(s => { if (!via.has(s.feed)) via.set(s.feed, new Set()); via.get(s.feed).add(s.key); });
    }
    const rootTxt = [...roots.values()].map(r => {
      const what = r.status === 'ONLY_A' ? 'missing in test run' : r.status === 'ONLY_B' ? 'new in test run'
        : ((r.changes || []).filter(c => !/adjusted_value|market_value/.test(c.column)).length ? r.changes.filter(c => !/adjusted_value|market_value/.test(c.column)) : (r.changes || [])).slice(0, 2)
          .map(c => `${c.column} ${isNum(c.a) ? fmtN(c.a) : c.a} → ${isNum(c.b) ? fmtN(c.b) : c.b}${c.pct != null ? ' (' + fmtP(c.pct) + ')' : ''}`).join(', ');
      return `${pretty(r.feedName)} ${r.key}: ${what}`;
    }).join(' + ');
    const viaTxt = [...via.entries()].map(([f, keys]) => `${feedName(job, f)} ${keys.size <= 3 ? [...keys].join(', ') : keys.size + ' rows'}`).join(' → ');
    return {title: rootTxt, via: viaTxt};
  }
  if (d.kind === 'REMOVED') return {title: `${childName} removed in the test run`};
  if (d.kind === 'ADDED') return {title: `${childName} added in the test run`};
  if (d.kind === 'MOVED') return {title: d.label};
  const m = /changed: (.*)$/.exec(d.label || '');
  return {title: `${childName} values changed with no linked reference change`, fields: m ? m[1] : ''};
}
const KIND_TXT = {REFERENCE_CHANGE: 'Reference data', OWN_CHANGE: 'Own change', ADDED: 'Added', REMOVED: 'Removed', MOVED: 'Moved'};

/**
 * Ranked causes for one link of an /explain answer.
 * ctx: {job, subject: {feed, key (raw) | null, label}, le: explain.links[i], parentDelta, parentLabel}
 */
function causesHtml(ctx) {
  const {job, le} = ctx;
  const m = le.measure;
  const childName = feedName(job, le.feed);
  if (!le.drivers || !le.drivers.length) return `<div class="empty">No ${esc(childName)} rows changed${ctx.subject.key ? ' for this ' + esc(feedName(job, ctx.subject.feed)) : ''}.</div>`;
  const maxAbs = Math.max(1e-9, ...le.drivers.map(d => Math.abs(+d.measureDelta || 0)));
  const total = ctx.parentDelta != null ? +ctx.parentDelta : le.drivers.reduce((a, d) => a + (+d.measureDelta || 0), 0);
  const main = le.drivers.filter(d => +d.measureDelta !== 0), quiet = le.drivers.length - main.length;
  return `<div class="causes">${le.drivers.map((d, i) => {
    const h = driverHeadline(job, d, childName);
    const md = +d.measureDelta || 0, t = tone(m, md);
    const w = Math.abs(md) / maxAbs * 50;
    const share = total ? Math.round(100 * md / total) : null;
    return `<div class="cause ${md === 0 && le.drivers.some(x => +x.measureDelta !== 0) ? 'quiet hide' : ''}" data-i="${i}">
      <button class="hd" type="button" aria-expanded="false">
        <span class="rank">${i + 1}</span>
        <span class="what"><span class="lbl">${esc(h.title)}</span>
          <div class="meta"><span class="badge ${d.kind}">${KIND_TXT[d.kind] || d.kind}</span>
            ${h.via ? ' via ' + esc(h.via) + ' · ' : ' · '}${plural(d.count, childName.toLowerCase() + ' row')}${h.fields ? ' · fields changed: ' + esc(h.fields) : ''}</div></span>
        <span class="impact" title="Change in ${esc(mName(m))} attributed to this cause">
          <span class="num ${t}">${arrow(md)} ${esc(fmtD(md))} <span class="muted small">${share != null && isFinite(share) ? share + '% of change' : ''}</span></span>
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
  if (d.chains && d.chains.length) {
    parts.push(`<div class="small muted">How the change travels (${d.chains.length > 1 ? d.chains.length + ' paths' : 'one path'}): from the ${esc(feedName(job, subject.feed).toLowerCase())} through the ${esc(childName.toLowerCase())} that use it, to the reference row that changed. Click a key for its own explanation.</div>`);
    for (const ch of d.chains.slice(0, 6)) {
      parts.push(`<div class="chain">${subj}${linkArrow(le.label || 'contains')}${childBox}${ch.steps.map((s, j) =>
        linkArrow('uses') + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '')).join('')}</div>`);
    }
    if (d.chains.length > 6) parts.push(`<p class="muted small">+${d.chains.length - 6} more paths</p>`);
  } else {
    parts.push(`<div class="chain">${subj}${linkArrow(le.label || 'contains')}${childBox}</div>`);
  }
  if (deltas.length) parts.push(`<p class="small"><b>Total change over these ${esc(childName.toLowerCase())} rows:</b> ${deltas.map(([c, v]) => `<span class="chip">${esc(c)} <span class="${tone(c, v)}">${fmtD(v)}</span></span>`).join(' ')}</p>`);
  const samples = d.samples || [];
  parts.push(`<p class="small"><b>${esc(childName)}${d.count > samples.length ? ` (first ${samples.length} of ${fmtInt(d.count)})` : ''}:</b> ${samples.map(k => {
    const raw = k.join(SEP);
    return `<a class="chip" href="${esc(hashFrom({v: 'row', f: le.feed, k: raw}))}">${esc(dispKey(k))}</a>`;
  }).join(' ')}</p>`);
  // actions
  const acts = [];
  const scopeNode = affectedScope(ctx, d);
  if (scopeNode) acts.push(`<a class="btn small ghost" href="${esc(hashFrom(scopeNode))}">Show these ${esc(childName.toLowerCase())} in the grid</a>`);
  if (d.chains && d.chains.length) {
    const roots = new Map();
    d.chains.forEach(ch => { const r = ch.steps[ch.steps.length - 1]; roots.set(r.feed + SEP + r.rawKey, r); });
    for (const r of [...roots.values()].slice(0, 3)) {
      acts.push(`<a class="btn small ghost" href="${esc(hashFrom({v: 'row', f: r.feed, k: r.rawKey}))}">Explain ${esc(feedName(job, r.feed))} ${esc(r.key)}</a>`);
      if (job.links.some(l => l.to === r.feed && isLookup(job, l)))
        acts.push(`<a class="btn small ghost" href="${esc(hashFrom({v: 'impact', f: r.feed}))}">Impact of all ${esc(feedName(job, r.feed).toLowerCase())} changes</a>`);
    }
  }
  if (acts.length) parts.push(`<div class="row" style="margin:6px 0 0">${acts.join('')}</div>`);
  return parts.join('');
}

/** Feed-view node listing the child rows behind one driver. */
function affectedScope(ctx, d) {
  const {job, le, subject} = ctx;
  const child = le.feed;
  const n = {v: 'feed', f: child, view: {}};
  if (d.kind === 'REFERENCE_CHANGE' && d.chains && d.chains.length) {
    const first = d.chains[0].steps[0];
    const l = job.links.find(x => x.from === child && x.to === first.feed);
    if (!l) return null;
    const g = [...new Set(d.chains.map(ch => ch.steps[0].rawKey))];
    return {...n, l: l.id, d: 'up', g, view: {tab: 'all'}, n: 'using ' + feedName(job, first.feed).toLowerCase() + ' ' + g.map(dispKey).slice(0, 3).join(', ')};
  }
  const tab = d.kind === 'REMOVED' ? 'onlyA' : d.kind === 'ADDED' ? 'onlyB' : 'changed';
  const own = d.kind === 'OWN_CHANGE' ? /changed: ([^,]*)/.exec(d.label || '') : null;
  const view = {tab, col: own ? own[1].trim() : '', sort: le.measure};
  if (subject.key) return {...n, l: le.link, d: 'down', g: [subject.key], view};
  return {...n, view};
}

function reconHtml(job, rec, parentName, childName) {
  if (!rec) return '';
  const un = +rec.unexplained || 0, pd = +rec.parentDelta || 0;
  const significant = Math.abs(un) > Math.max(1, Math.abs(pd) * 0.001);
  const ex = +rec.explainedDelta || 0;
  return `<div class="recon" role="group" aria-label="Measure reconciliation">
    <div class="box"><div class="l">Change in ${esc(parentName)} ${esc(mName(rec.column))}</div><div class="v ${tone(rec.column, pd)}">${fmtD(pd)}</div></div>
    <div class="box"><div class="l">Explained by ${esc(childName.toLowerCase())} changes</div><div class="v">${fmtD(ex)}</div></div>
    <div class="box ${significant ? 'unexpl' : 'ok'}"><div class="l">Unexplained remainder</div><div class="v">${fmtD(un)}</div>
      <div class="small">${significant ? 'Not accounted for by the linked rows: check aggregation, scope or rounding.' : 'Fully reconciled'}</div></div>
    <div class="box"><div class="l">Explained</div><div class="v">${rec.explainedPct != null ? fmtN(rec.explainedPct, 1) + '%' : '–'}</div>
      <div class="stack" aria-hidden="true"><i style="width:${Math.max(0, Math.min(100, +rec.explainedPct || 0))}%;background:var(--neutral)"></i></div></div>
  </div>`;
}

function bindCauses(el, ctx) {
  const q = $('[data-quiet]', el);
  if (q) q.onclick = () => { $$('.cause.quiet', el).forEach(c => c.classList.remove('hide')); q.remove(); };
  $$('.cause', el).forEach(c => {
    const btn = $('.hd', c), bd = $('.bd', c);
    btn.onclick = () => {
      const open = bd.classList.contains('hide');
      if (open && !bd.innerHTML) bd.innerHTML = causeBodyHtml(ctx, ctx.le.drivers[+c.dataset.i]);
      bd.classList.toggle('hide', !open);
      btn.setAttribute('aria-expanded', String(open));
    };
  });
}

/**
 * The API buckets rows by root cause AND by which of their own fields changed, so one security price change can show
 * up as three causes. For ranking, merge reference-change buckets that share the same root row(s).
 */
function mergeDrivers(le) {
  if (le._merged) return le;
  const out = [], byRoot = new Map();
  for (const d of le.drivers) {
    if (d.kind !== 'REFERENCE_CHANGE' || !d.chains || !d.chains.length) { out.push(d); continue; }
    const rk = [...new Set(d.chains.map(ch => { const r = ch.steps[ch.steps.length - 1]; return r.feed + SEP + r.rawKey; }))].sort().join('|');
    const m = byRoot.get(rk);
    if (!m) { const c = {...d, deltas: {...d.deltas}, samples: [...(d.samples || [])], chains: [...d.chains], parts: 1}; byRoot.set(rk, c); out.push(c); continue; }
    m.count += d.count; m.parts++;
    m.measureDelta = String((+m.measureDelta || 0) + (+d.measureDelta || 0));
    for (const [k, v] of Object.entries(d.deltas || {})) m.deltas[k] = String((+m.deltas[k] || 0) + (+v || 0));
    for (const x of d.samples || []) if (m.samples.length < 25) m.samples.push(x);
    for (const ch of d.chains) if (!m.chains.some(y => y.steps.map(s => s.feed + s.rawKey).join() === ch.steps.map(s => s.feed + s.rawKey).join())) m.chains.push(ch);
    const own = /changed: (.*)$/.exec(d.label || ''), mo = /changed: (.*)$/.exec(m.label || '');
    if (own && mo) m.label = m.label.replace(/changed: .*$/, 'changed: ' + [...new Set((mo[1] + ', ' + own[1]).split(', '))].join(', '));
  }
  out.sort((a, b) => Math.abs(+b.measureDelta || 0) - Math.abs(+a.measureDelta || 0) || b.count - a.count);
  return {...le, drivers: out, _merged: true};
}

/**
 * "What changed and why" block for a subject (whole feed or one row): one tab per outgoing link, measure picker,
 * reconciliation and ranked causes. Loads /explain itself.
 */
async function whyBlock(el, job, subject, opts = {}) {
  let exp = opts.explain;
  let linkIdx = 0;
  const render = () => {
    const links = (exp.links || []).filter(l => l.drivers).map(mergeDrivers);
    if (!links.length) { el.innerHTML = `<div class="empty">${esc(feedName(job, subject.feed))} has no linked datasets to explain the change.</div>`; return; }
    const le = links[Math.min(linkIdx, links.length - 1)];
    const parentDelta = subject.key ? (le.reconciliation ? le.reconciliation.parentDelta : null)
      : (opts.parentTotals && opts.parentTotals[le.measure] != null ? opts.parentTotals[le.measure] : null);
    const rec = le.reconciliation || (parentDelta != null ? (() => {
      const ex = le.drivers.reduce((a, d) => a + (+d.measureDelta || 0), 0);
      return {column: le.measure, parentDelta, explainedDelta: ex, unexplained: +parentDelta - ex, explainedPct: +parentDelta ? 100 * ex / +parentDelta : null};
    })() : null);
    const ctx = {job, subject, le, parentDelta};
    el.innerHTML = `
      ${links.length > 1 ? `<div class="tabs" role="tablist" aria-label="Linked dataset to follow">${links.map((l, i) =>
        `<button type="button" role="tab" data-li="${i}" class="${l === le ? 'on' : ''}" aria-selected="${l === le}">${esc(l.label || feedName(job, l.feed))} <span class="muted small">(${esc(feedName(job, l.feed))})</span></button>`).join('')}</div>` : ''}
      <div class="row center" style="margin-bottom:4px">
        <label class="f">Measure<select data-measure>${(le.measures || []).map(c => `<option value="${esc(c)}" ${c === le.measure ? 'selected' : ''}>${esc(mName(c))}</option>`).join('')}</select></label>
        <span class="small muted">Causes are ranked by their effect on ${esc(mName(le.measure))}: the summed change of the ${esc(feedName(job, le.feed).toLowerCase())} rows they explain. Click a cause to see the full path.</span>
      </div>
      ${reconHtml(job, rec, subject.key ? subject.label : feedName(job, subject.feed), feedName(job, le.feed))}
      ${causesHtml(ctx)}`;
    $$('[data-li]', el).forEach(b => b.onclick = () => { linkIdx = +b.dataset.li; render(); });
    $('[data-measure]', el).onchange = async e => {
      el.style.opacity = .5;
      try { exp = await api(`/jobs/${job.id}/explain` + qs({feed: subject.feed, key: subject.key, measure: e.target.value})); }
      catch (err) { toast(err.message, true); }
      el.style.opacity = 1;
      render();
    };
    bindCauses(el, ctx);
    if (opts.openFirst) { const b = $('.cause .hd', el); if (b) b.click(); }
  };
  if (!exp) exp = await api(`/jobs/${job.id}/explain` + qs({feed: subject.feed, key: subject.key}));
  render();
  return exp;
}

// ================================================================ overview
function kpisHtml(job, feedId, sum, max = 6) {
  const cols = (sum.columns || []).filter(c => c.numeric && c.totalDiff != null)
    .sort((a, b) => measureRank(a.column) - measureRank(b.column) || (+b.totalDiff !== 0) - (+a.totalDiff !== 0));
  const shown = cols.filter(c => +c.totalDiff !== 0).concat(cols.filter(c => +c.totalDiff === 0)).slice(0, max)
    .sort((a, b) => measureRank(a.column) - measureRank(b.column));
  if (!shown.length) return '';
  return `<div class="kpis">${shown.map(c => {
    const t = tone(c.column, c.totalDiff);
    const href = hashFrom({v: 'feed', f: feedId, view: {tab: 'changed', col: +c.mismatches ? c.column : '', sort: c.column}});
    return `<a class="kpi" href="${esc(href)}" style="text-decoration:none;color:inherit" title="Rows where ${esc(c.column)} differs, biggest change first">
      <div class="n">${esc(mName(c.column))}</div>
      <div class="dv ${t}">${+c.totalDiff ? arrow(c.totalDiff) + ' ' : ''}${esc(fmtC(c.totalDiff, true))} <span class="pc ${t}">${esc(fmtP(c.totalDiffPct))}</span></div>
      <div class="ab" title="${esc(fmtN(c.totalA))} → ${esc(fmtN(c.totalB))}">${esc(fmtC(c.totalA))} → ${esc(fmtC(c.totalB))} · ${plural(c.mismatches, 'row')} differ</div></a>`;
  }).join('')}</div>`;
}

async function showOverview(job, seq) {
  const tops = topFeeds(job);
  const top = tops[0];
  const sum = top.summary || {};
  const refs = refFeeds(job);
  app.innerHTML = `
    <div class="pagehead"><div><h1>${esc(job.name)} <span class="badge ${job.feeds.some(f => f.status === 'DIFF') ? 'DIFF' : 'MATCH'}">${job.feeds.some(f => f.status === 'DIFF') ? 'DIFFERENCES' : 'ALL MATCH'}</span></h1>
      <div class="sub">${plural(job.feeds.length, 'dataset')} · ${plural(job.links.length, 'link')} · run ${esc(new Date(job.created).toLocaleString(LOCALE))}${job.finished ? ` · ${Math.max(0, (new Date(job.finished) - new Date(job.created)) / 1000).toFixed(1)} s` : ''}</div></div>
      <div class="row" style="margin:0"><a class="btn ghost" href="#/edit/${esc(job.id)}">Edit rules and re-run</a><a class="btn ghost" href="/api/jobs/${esc(job.id)}/export${qs({feed: top.id})}">Export ${esc(feedName(job, top.id))} to Excel</a></div>
    </div>
    <div id="stale"></div>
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
        <section class="panel" aria-labelledby="h-ref"><div class="panel-h"><h2 id="h-ref">Reference data changes</h2></div><div id="refs"><div class="loading">Loading…</div></div></section>
        <section class="panel" aria-labelledby="h-files"><h2 id="h-files">Datasets compared</h2>
          <div style="overflow-x:auto"><table><thead><tr><th>Dataset and files (A / B)</th><th class="num">Changed</th><th class="num">Removed</th><th class="num">Added</th></tr></thead><tbody>
          ${job.feeds.map(f => { const s = f.summary || {}; return `<tr><td class="wrap"><a href="${esc(hashFrom({v: 'feed', f: f.id}))}">${esc(feedName(job, f.id))}</a>
            <div class="small muted">${esc(s.baselineFile)} / ${esc(s.testrunFile)}</div></td>
            <td class="num ${s.matchedWithDiffs ? 'worse' : ''}">${fmtInt(s.matchedWithDiffs)}</td><td class="num ${s.onlyInA ? 'worse' : ''}">${fmtInt(s.onlyInA)}</td><td class="num ${s.onlyInB ? 'worse' : ''}">${fmtInt(s.onlyInB)}</td></tr>`; }).join('')}
          </tbody></table></div></section>
      </div>
    </div>`;
  requestAnimationFrame(() => drawLineageEdges(job));
  const totals = {};
  (sum.columns || []).forEach(c => { if (c.numeric) totals[c.column] = c.totalDiff; });
  whyBlock($('#why'), job, {feed: top.id, key: null, label: 'All rows'}, {parentTotals: totals, openFirst: true})
    .catch(e => { $('#why').innerHTML = `<div class="empty">Could not explain: ${esc(e.message)}</div>`; });
  // reference feeds: impact + stale checks
  const impacts = await Promise.all(refs.map(f => api(`/jobs/${job.id}/impact` + qs({feed: f.id, limit: 500})).then(r => [f, r]).catch(() => [f, []])));
  if (seq !== renderSeq) return;
  const stale = [];
  impacts.forEach(([f, rows]) => rows.forEach(r => (r.usedBy || []).forEach(u => { if (u.warning) stale.push({f, r, u}); })));
  if (stale.length) {
    const byFeed = new Map();
    stale.forEach(s => { if (!byFeed.has(s.f.id)) byFeed.set(s.f.id, []); byFeed.get(s.f.id).push(s); });
    $('#stale').innerHTML = `<div class="warnbox" role="alert"><b>Possible stale data.</b> ${[...byFeed.entries()].map(([fid, list]) => {
      const users = list.reduce((a, s) => a + (+s.u.rowsA || 0), 0);
      return `${plural(list.length, feedName(job, fid).toLowerCase() + ' row')} changed (${list.slice(0, 5).map(s => `<a href="${esc(hashFrom({v: 'row', f: fid, k: s.r.rawKey}))}">${esc(dispKey(s.r.key))}</a>`).join(', ')}${list.length > 5 ? ', …' : ''})
        but none of the ${plural(users, esc(feedName(job, list[0].u.feed).toLowerCase()) + " row")} that use ${list.length === 1 ? "it" : "them"} changed. They may not have been recalculated in the test run.
        <a href="${esc(hashFrom({v: 'impact', f: fid}))}">Review ${esc(feedName(job, fid).toLowerCase())} impact</a>`;
    }).join('<br>')}</div>`;
  }
  $('#refs').innerHTML = impacts.length ? impacts.map(([f, rows]) => {
    const s = f.summary || {};
    const nStale = rows.filter(r => (r.usedBy || []).some(u => u.warning)).length;
    return `<div style="margin-bottom:12px"><div class="row center" style="margin-bottom:4px"><b>${esc(feedName(job, f.id))}</b>
        <span class="badge ${s.status}">${s.status}</span>
        <span class="small muted">${plural(s.matchedWithDiffs || 0, 'changed row')}, ${fmtInt(s.onlyInA || 0)} removed, ${fmtInt(s.onlyInB || 0)} added${nStale ? ` · <span class="badge STALE">${nStale} possibly stale</span>` : ''}</span>
        <span class="spacer"></span><a class="btn small ghost" href="${esc(hashFrom({v: 'impact', f: f.id}))}">Impact view</a></div>
      ${rows.length ? `<table><tbody>${rows.slice(0, 4).map(r => `<tr class="clickable" data-href="${esc(hashFrom({v: 'row', f: f.id, k: r.rawKey}))}">
          <td class="key"><a href="${esc(hashFrom({v: 'row', f: f.id, k: r.rawKey}))}">${esc(dispKey(r.key))}</a></td>
          <td class="wrap small">${r.status === 'DIFF' ? (r.changes || []).slice(0, 2).map(c => `${esc(c.column)} ${esc(fmtN(c.a))} → <b>${esc(fmtN(c.b))}</b>`).join('; ') : `<span class="badge ${r.status}">${r.status === 'ONLY_A' ? 'removed' : 'added'}</span>`}</td>
          <td class="num small">used by ${fmtInt(r.referencingRows)}${(r.usedBy || []).some(u => u.warning) ? ' <span class="badge STALE">stale?</span>' : ''}</td></tr>`).join('')}</tbody></table>
        ${rows.length > 4 ? `<div class="small muted">+${rows.length - 4} more</div>` : ''}` : '<div class="small muted">No changes.</div>'}</div>`;
  }).join('') : '<div class="small muted">No dataset in this reconciliation is used as reference data.</div>';
  $$('#refs tr[data-href]').forEach(tr => tr.onclick = e => { if (e.target.tagName !== 'A') location.hash = tr.dataset.href; });
}

// ================================================================ feed view
const TABS = [['changed', 'Changed'], ['onlyA', 'Removed (only in A)'], ['onlyB', 'Added (only in B)'], ['equal', 'Unchanged'], ['all', 'All matched'], ['dups', 'Duplicate keys']];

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

let FV = null;   // feed view data: {sum, rows}

async function showFeed(job, seq) {
  const fid = CUR.f;
  const feed = feedOf(job, fid);
  if (!feed) throw new Error('No dataset ' + fid + ' in this reconciliation');
  const scopeQ = {feed: fid, link: CUR.l, dir: CUR.l ? CUR.d : null, group: CUR.l ? CUR.g : null};
  const sum = await api(`/jobs/${job.id}/summary` + qs(scopeQ));
  if (seq !== renderSeq) return;
  FV = {sum, scopeQ};
  const v = CUR.view;
  if (!v.tab) v.tab = sum.matchedWithDiffs ? 'changed' : sum.onlyInA ? 'onlyA' : sum.onlyInB ? 'onlyB' : 'all';
  const scoped = !!CUR.l && CUR.g.length;
  const isRef = job.links.some(l => l.to === fid && isLookup(job, l));
  const groupings = groupingsOf(job, fid);
  const numericCols = sum.columns.filter(c => c.numeric);
  const card = (label, val, tab, cls, title) => `<button type="button" class="card ${cls || ''} ${v.tab === tab ? 'on' : ''}" data-tab="${tab}" title="${esc(title || '')}">
      <div class="v">${typeof val === 'number' ? fmtInt(val) : esc(val)}</div><div class="l">${esc(label)}</div></button>`;
  app.innerHTML = `
    ${crumbs(job)}
    <div class="pagehead"><div><h1>${esc(scopeText(job, CUR))} <span class="badge ${sum.status}">${sum.status}</span></h1>
      <div class="sub">Baseline <b>${esc(sum.baselineFile)}</b> vs test run <b>${esc(sum.testrunFile)}</b> · key ${esc(sum.keyColumns.join(' + '))}
        ${sum.allowDuplicateKeys ? ' · rows sharing a key are consolidated' : ''}${sum.elapsedMs != null ? ` · compared in ${fmtInt(sum.elapsedMs)} ms` : ''}</div></div>
      <div class="row" style="margin:0">
        ${scoped ? `<a class="btn ghost" href="${esc(hashFrom({v: 'feed', f: fid}))}">All ${esc(feedName(job, fid).toLowerCase())}</a>` : ''}
        ${isRef ? `<a class="btn ghost" href="${esc(hashFrom({v: 'impact', f: fid}))}">Reference data impact</a>` : ''}
        <a class="btn ghost" href="/api/jobs/${esc(job.id)}/export${qs(scopeQ)}">Export to Excel</a>
      </div></div>
    <div class="panel tight">${lineageHtml(job, {compact: true, current: fid, hrefFor: f => hashFrom({v: 'feed', f: f.id})})}</div>
    ${schemaNote(sum)}
    <div class="cards">
      ${card('Rows A / B', fmtInt(sum.rowsA) + ' / ' + fmtInt(sum.rowsB), 'all', '', 'Rows in baseline / test run')}
      ${card('Changed', sum.matchedWithDiffs, 'changed', sum.matchedWithDiffs ? 'bad' : 'good', 'Keys in both runs with at least one difference')}
      ${card('Removed (only in A)', sum.onlyInA, 'onlyA', sum.onlyInA ? 'bad' : 'good')}
      ${card('Added (only in B)', sum.onlyInB, 'onlyB', sum.onlyInB ? 'bad' : 'good')}
      ${card('Unchanged', sum.matchedEqual, 'equal', 'good')}
      <div class="card ${sum.cellDiffs ? 'bad' : 'good'}"><div class="v">${fmtInt(sum.cellDiffs)}</div><div class="l">Cell differences</div></div>
      ${!scoped ? card(sum.allowDuplicateKeys ? 'Keys with several rows A / B' : 'Duplicate keys A / B', fmtInt(sum.duplicateKeysA) + ' / ' + fmtInt(sum.duplicateKeysB), 'dups',
        (sum.duplicateKeysA + sum.duplicateKeysB) && !sum.allowDuplicateKeys ? 'bad' : '') : ''}
    </div>
    <div class="grid-60">
      <section class="panel" aria-labelledby="h-cols"><div class="panel-h"><h2 id="h-cols">Columns</h2>
        <label class="small"><input type="checkbox" id="allcols"> show unchanged columns</label></div>
        <div class="tablewrap" style="max-height:430px" id="coltable"></div>
        <p class="small muted">Totals are over ${scoped ? 'the rows in this scope' : 'all rows'} of each run. Click a column to list the rows where it differs, biggest change first.</p></section>
      <section class="panel" aria-labelledby="h-fwhy"><div class="panel-h"><h2 id="h-fwhy">Why did these rows change?</h2></div><div id="fwhy" class="narrow scrollpane"><div class="loading">Loading…</div></div></section>
    </div>
    <section class="panel" aria-labelledby="h-rows">
      <div class="tabs" role="tablist" aria-label="Rows to show" id="h-rows">
        ${TABS.filter(([t]) => t !== 'dups' || !scoped).map(([t, l]) => {
          const n = t === 'changed' ? sum.matchedWithDiffs : t === 'onlyA' ? sum.onlyInA : t === 'onlyB' ? sum.onlyInB : t === 'equal' ? sum.matchedEqual : t === 'all' ? sum.matchedKeys : null;
          return `<button type="button" role="tab" data-tab="${t}" class="${v.tab === t ? 'on' : ''}" aria-selected="${v.tab === t}">${esc(l)}${n != null ? ` <span class="muted">${fmtInt(n)}</span>` : ''}</button>`;
        }).join('')}
        ${!scoped ? groupings.map(g => `<button type="button" role="tab" data-tab="groups:${esc(g.name)}" class="${v.tab === 'groups:' + g.name ? 'on' : ''}">${esc(g.label)}</button>`).join('') : ''}
      </div>
      <div class="filters" id="filters"></div>
      <div id="grid"><div class="loading">Loading rows…</div></div>
    </section>`;
  requestAnimationFrame(() => drawLineageEdges(job));
  $$('[data-tab]').forEach(b => b.onclick = () => setView({tab: b.dataset.tab, page: 0, col: b.dataset.tab === v.tab ? v.col : '', q: b.dataset.tab === v.tab ? v.q : '', filter: ''}));
  const renderCols = all => {
    const cols = sum.columns.filter(c => all || c.mismatches > 0 || (c.numeric && +c.totalDiff !== 0));
    $('#coltable').innerHTML = cols.length ? `<table><thead><tr><th>Column</th><th class="num">Rows differing</th>
      <th class="num">Total A</th><th class="num">Total B</th><th class="num">Change</th><th class="num">%</th></tr></thead><tbody>
      ${cols.map(c => { const t = tone(c.column, c.totalDiff); return `<tr class="clickable" data-col="${esc(c.column)}" tabindex="0" title="${esc(c.rule)}">
        <td><b>${esc(c.column)}</b> <span class="muted small">${esc(c.numeric ? '' : 'text')}</span></td>
        <td class="num ${c.mismatches ? 'worse' : ''}" title="${fmtN(c.matchPct, 2)}% of matched keys equal">${fmtInt(c.mismatches)}</td>
        <td class="num">${fmtN(c.totalA, 2)}</td><td class="num">${fmtN(c.totalB, 2)}</td>
        <td class="num ${t}">${c.totalDiff != null && +c.totalDiff !== 0 ? arrow(c.totalDiff) + ' ' + fmtD(c.totalDiff) : ''}</td><td class="num ${t}">${+c.totalDiff ? fmtP(c.totalDiffPct) : ''}</td></tr>`; }).join('')}
      </tbody></table>` : '<div class="empty">All compared columns match.</div>';
    $$('#coltable tr[data-col]').forEach(tr => {
      const goCol = () => { const c = sum.columns.find(x => x.column === tr.dataset.col); setView({tab: 'changed', col: c.mismatches ? c.column : '', sort: c.numeric ? c.column : v.sort, page: 0}); };
      tr.onclick = goCol; tr.onkeydown = e => { if (e.key === 'Enter') goCol(); };
    });
  };
  renderCols(false);
  $('#allcols').onchange = e => renderCols(e.target.checked);
  renderFilters(job, sum, groupings);
  loadGrid(job);
  feedWhy(job, fid, sum, seq).catch(e => { $('#fwhy').innerHTML = `<div class="empty">${esc(e.message)}</div>`; });
}

/** Picks the most useful explanation for the rows in this view. */
async function feedWhy(job, fid, sum, seq) {
  const el = $('#fwhy');
  const scoped = CUR.l && CUR.g.length;
  const l = CUR.l ? linkOf(job, CUR.l) : null;
  if (scoped && CUR.d === 'down' && CUR.g.length === 1 && sameCols(l.fromColumns, feedOf(job, l.from).keyColumns)) {
    // e.g. trades of portfolio P001: explain that portfolio row through this link
    const exp = await api(`/jobs/${job.id}/explain` + qs({feed: l.from, key: CUR.g[0]}));
    if (seq !== renderSeq) return;
    exp.links = exp.links.filter(x => x.link === l.id);
    return whyBlock(el, job, {feed: l.from, key: CUR.g[0], label: feedName(job, l.from) + ' ' + dispKey(CUR.g[0])}, {explain: exp});
  }
  if (scoped && CUR.d === 'up' && CUR.g.length <= 3) {
    // e.g. trades that use collateral COL0005: what changed on that collateral, and did its users follow?
    const exps = await Promise.all(CUR.g.map(g => api(`/jobs/${job.id}/explain` + qs({feed: l.to, key: g})).catch(() => null)));
    if (seq !== renderSeq) return;
    el.innerHTML = exps.filter(Boolean).map(x => subjectSummary(job, l.to, x, true)).join('') || '<div class="empty">Nothing to explain.</div>';
    return;
  }
  if (!scoped) {
    const inc = job.links.find(x => x.to === fid && !isLookup(job, x)) || job.links.find(x => x.to === fid);
    if (inc) {
      const exp = await api(`/jobs/${job.id}/explain` + qs({feed: inc.from}));
      if (seq !== renderSeq) return;
      exp.links = exp.links.filter(x => x.link === inc.id);
      const parent = feedOf(job, inc.from), totals = {};
      if (!isLookup(job, inc)) ((parent.summary || {}).columns || []).forEach(c => { if (c.numeric) totals[c.column] = c.totalDiff; });
      return whyBlock(el, job, {feed: inc.from, key: null, label: 'All rows'}, {explain: exp, parentTotals: totals});
    }
    if (job.links.some(x => x.from === fid)) return whyBlock(el, job, {feed: fid, key: null, label: 'All rows'},
      {parentTotals: Object.fromEntries(sum.columns.filter(c => c.numeric).map(c => [c.column, c.totalDiff]))});
  }
  el.innerHTML = '<div class="empty">Open a row to see why it changed.</div>';
}

/** Compact "what changed on this row, from where, and who uses it" (used for up-scopes and the impact view). */
function subjectSummary(job, feed, x, withTitle) {
  const key = dispKey(x.key);
  const raw = (x.key || []).join(SEP);
  const chains = (x.rootCauses || []);
  return `<div style="margin-bottom:10px">
    ${withTitle ? `<h3><a href="${esc(hashFrom({v: 'row', f: feed, k: raw}))}">${esc(feedName(job, feed))} ${esc(key)}</a> <span class="badge ${x.status}">${esc(x.status)}</span></h3>` : ''}
    ${(x.changes || []).length ? `<div class="small">${changeList(x.changes, 8)}</div>` : ''}
    ${chains.length ? `<div class="small muted" style="margin-top:6px">Caused by:</div>${chains.slice(0, 3).map(ch => `<div class="chain">${ch.steps.map((s, j) => (j ? linkArrow('uses') : '') + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '')).join('')}</div>`).join('')}` : ''}
    ${(x.usedBy || []).filter(u => u.warning).map(u => `<div class="warnbox" style="margin-top:8px"><b>Stale?</b> ${esc(u.warning)}</div>`).join('')}
  </div>`;
}

function schemaNote(s) {
  const parts = [];
  if (s.columnsOnlyInA && s.columnsOnlyInA.length) parts.push('Columns only in the baseline: ' + s.columnsOnlyInA.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.columnsOnlyInB && s.columnsOnlyInB.length) parts.push('Columns only in the test run: ' + s.columnsOnlyInB.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.columnsIgnored && s.columnsIgnored.length) parts.push('<span class="muted">Not compared:</span> ' + s.columnsIgnored.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.truncated) parts.push('<b>Detail rows were capped</b> (counts are exact). Raise recon.engine.max-detail-rows to keep more.');
  return parts.length ? `<div class="small" style="margin:-4px 0 10px">${parts.join(' &nbsp; ')}</div>` : '';
}

function renderFilters(job, sum, groupings) {
  const v = CUR.view, el = $('#filters');
  const sizeSel = `<label class="f">Rows per page<select id="f-size">${[25, 50, 100, 250, 500].map(n => `<option ${n === v.size ? 'selected' : ''}>${n}</option>`).join('')}</select></label>`;
  const search = `<label class="f">Search key or value<input type="text" id="f-search" value="${esc(v.q)}" placeholder="e.g. TRD0000123" aria-label="Search key or value"></label>`;
  if (v.tab.startsWith('groups:')) {
    el.innerHTML = `${search}<label class="f">Show<select id="f-gf"><option value="">Groups with issues</option><option value="all" ${v.filter === 'all' ? 'selected' : ''}>All groups</option></select></label>${sizeSel}`;
    $('#f-gf').onchange = e => setView({filter: e.target.value, page: 0});
  } else if (v.tab === 'dups') {
    el.innerHTML = '';
  } else {
    const compare = ['changed', 'all', 'equal'].includes(v.tab);
    el.innerHTML = `${search}
      ${compare && v.tab !== 'equal' ? `<label class="f">Column differs<select id="f-col"><option value="">any column</option>
        ${sum.columns.filter(c => c.mismatches > 0).map(c => `<option ${c.column === v.col ? 'selected' : ''}>${esc(c.column)}</option>`).join('')}</select></label>` : ''}
      ${compare ? `<label class="f">Sort by<select id="f-sort"><option value="">key order</option>
        ${sum.columns.map(c => `<option value="${esc(c.column)}" ${c.column === v.sort ? 'selected' : ''}>${c.numeric ? 'biggest change in ' : ''}${esc(c.column)}</option>`).join('')}</select></label>
      <label class="small" style="align-self:center"><input type="checkbox" id="f-cols" ${v.cols === 'all' ? 'checked' : ''}> show unchanged columns</label>` : ''}
      ${sizeSel}`;
    if ($('#f-col')) $('#f-col').onchange = e => setView({col: e.target.value, page: 0});
    if ($('#f-sort')) $('#f-sort').onchange = e => setView({sort: e.target.value, page: 0});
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
  const base = {...FV.scopeQ, page: v.page, size: v.size, search: v.q};
  let q;
  if (v.tab.startsWith('groups:')) q = {feed: CUR.f, tab: 'groups', grouping: v.tab.slice(7), filter: v.filter === 'all' ? 'all' : 'diffs', page: v.page, size: v.size, search: v.q};
  else if (v.tab === 'changed') q = {...base, tab: 'compare', filter: 'diffs', column: v.col, sort: v.sort};
  else if (v.tab === 'all') q = {...base, tab: 'compare', filter: 'all', column: v.col, sort: v.sort};
  else if (v.tab === 'equal') q = {...base, tab: 'compare', filter: 'equal', sort: v.sort};
  else q = {...base, tab: v.tab};
  let d;
  try { d = await api(`/jobs/${job.id}/rows` + qs(q)); } catch (e) { g.innerHTML = `<div class="empty">${esc(e.message)}</div>`; return; }
  if (seq !== renderSeq) return;
  if (v.tab.startsWith('groups:')) g.innerHTML = groupsTable(job, d, v.tab.slice(7));
  else if (v.tab === 'dups') g.innerHTML = dupsTable(d);
  else if (v.tab === 'onlyA' || v.tab === 'onlyB') g.innerHTML = sideTable(job, d);
  else g.innerHTML = compareTable(job, d);
  if (v.tab !== 'dups') g.insertAdjacentHTML('beforeend', pager(d));
  $$('[data-page]', g).forEach(b => b.onclick = () => setView({page: +b.dataset.page}));
  $$('th[data-sort]', g).forEach(th => th.onclick = () => setView({sort: th.dataset.sort === v.sort ? '' : th.dataset.sort, page: 0}));
  $$('[data-go]', g).forEach(b => b.onclick = e => { e.stopPropagation(); location.hash = b.dataset.go; });
  $$('tr[data-row]', g).forEach(tr => {
    tr.onclick = e => { if (!e.target.closest('a,button')) location.hash = tr.dataset.row; };
    tr.onkeydown = e => { if (e.key === 'Enter' && e.target === tr) location.hash = tr.dataset.row; };
  });
  FV.rows = d;
}

function drillButtons(job, r) {
  const links = r.links || [];
  if (!links.length) return '<span class="muted small">–</span>';
  return `<div class="drills">${links.map(lk => {
    const down = lk.direction === 'down';
    const disp = (lk.display || []).map(dispKey);
    const n = lk.issues ? (lk.rowsA <= 1 && lk.rowsB <= 1 ? 'changed' : lk.issues + ' with issues') : '';
    const node = {v: 'feed', f: lk.feed, l: lk.link, d: lk.direction, g: lk.groups, n, view: {tab: lk.issues ? '' : 'all'}};
    const fname = feedName(job, lk.feed);
    const single = (lk.rowsA <= 1 && lk.rowsB <= 1);
    const what = single && disp.length === 1 ? disp[0] : fmtInt(Math.max(lk.rowsA, lk.rowsB)) + ' rows';
    const title = `${lk.label || ''}${lk.label ? ': ' : ''}${fname} ${disp.join(', ')} · rows A ${fmtInt(lk.rowsA)} / B ${fmtInt(lk.rowsB)}${lk.issues ? ' · ' + lk.issues + ' with issues' : ' · all match'}`;
    return `<button type="button" class="drillbtn ${down ? '' : 'up'}" data-go="${esc(hashFrom(node))}" title="${esc(title)}" aria-label="${esc((down ? 'Drill down to ' : 'Drill up to ') + title)}">
      ${down ? '' : '▴ '}${esc(fname)} ${esc(what)}${lk.issues ? ` · <span class="iss">${single ? 'changed' : fmtInt(lk.issues) + ' changed'}</span>` : ''}${down ? ' ▸' : ''}</button>`;
  }).join('')}</div>`;
}

function cellHtml(c, col) {
  const numeric = col.numeric, cls = numeric ? 'num' : '';
  if (!c.m) {
    if (c.a === c.b || c.b == null) return `<td class="${cls}">${esc(numeric ? fmtN(c.a) : c.a)}</td>`;
    return `<td class="${cls}">${esc(numeric ? fmtN(c.a) : c.a)}<div class="within" title="Different but within tolerance">≈ ${esc(numeric ? fmtN(c.b) : c.b)}</div></td>`;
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
const statusTxt = s => ({DIFF: 'changed', MATCH: 'same', ONLY_A: 'removed', ONLY_B: 'added'}[s] || s);

function compareTable(job, d) {
  if (!d.rows.length) return `<div class="empty">No rows${CUR.view.q ? ' match the search' : ''}.</div>`;
  const v = CUR.view;
  let idx = d.columns.map((c, i) => i);
  if (v.cols !== 'all' && v.tab !== 'equal') {
    const shown = idx.filter(i => d.rows.some(r => r.cells[i].m) || d.columns[i].name === v.sort);
    if (shown.length) idx = shown;
  }
  return `<div class="tablewrap"><table aria-label="Rows, baseline to test run"><thead><tr>${d.keyColumns.map(k => `<th>${esc(k)}</th>`).join('')}
      <th>Status</th><th>Linked data</th>
      ${idx.map(i => { const c = d.columns[i]; return `<th class="${c.numeric ? 'num sortable' : 'sortable'} ${v.sort === c.name ? 'sorted' : ''}" data-sort="${esc(c.name)}" title="${esc(c.rule)}. Click to sort${c.numeric ? ' by biggest change' : ''}." aria-sort="${v.sort === c.name ? 'descending' : 'none'}">${esc(c.name)}${v.sort === c.name ? ' ▾' : ''}</th>`; }).join('')}</tr></thead><tbody>
    ${d.rows.map(r => `<tr class="clickable" tabindex="0" data-row="${esc(hashFrom({v: 'row', f: CUR.f, k: r.rawKey}))}">${r.key.map(k => `<td class="key">${esc(k)}</td>`).join('')}
      <td><span class="badge ${r.status}">${statusTxt(r.status)}</span>${r.status === 'DIFF' ? ` <button type="button" class="whybtn" data-go="${esc(hashFrom({v: 'row', f: CUR.f, k: r.rawKey}))}">Why?</button>` : ''}</td>
      <td>${drillButtons(job, r)}</td>
      ${idx.map(i => cellHtml(r.cells[i], d.columns[i])).join('')}</tr>`).join('')}
    </tbody></table></div>${d.truncated ? '<p class="muted small">Detail rows were capped; counts above are exact.</p>' : ''}`;
}

function sideTable(job, d) {
  if (!d.rows.length) return '<div class="empty">No rows.</div>';
  const hdr = d.headers || [];
  return `<div class="tablewrap"><table><thead><tr><th>Status</th><th>Linked data</th>${hdr.map(h => `<th>${esc(h)}</th>`).join('')}</tr></thead><tbody>
    ${d.rows.map(r => `<tr class="clickable" tabindex="0" data-row="${esc(hashFrom({v: 'row', f: CUR.f, k: r.rawKey}))}"><td><span class="badge ${r.status}">${statusTxt(r.status)}</span></td><td>${drillButtons(job, r)}</td>
      ${(r.row || []).map((x, i) => `<td class="${isNum(x) && !d.keyColumns.includes(hdr[i]) ? 'num' : ''} ${d.keyColumns.includes(hdr[i]) ? 'key' : ''}">${esc(isNum(x) && !d.keyColumns.includes(hdr[i]) && !/_id$|date/i.test(hdr[i] || '') ? fmtN(x) : x)}</td>`).join('')}</tr>`).join('')}</tbody></table></div>`;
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
  return `<div class="tablewrap"><table><thead><tr><th>Side</th><th>Key</th><th class="num">Rows with this key</th></tr></thead><tbody>
    ${d.rows.map(r => `<tr><td>${esc(r.side === 'A' ? 'Baseline (A)' : r.side === 'B' ? 'Test run (B)' : r.side)}</td><td>${esc(dispKey(r.key))}</td><td class="num">${fmtInt(r.count)}</td></tr>`).join('')}</tbody></table></div>
    <p class="muted small">${FV.sum.allowDuplicateKeys ? 'These keys have several rows; they were consolidated into one row per key before comparing.' : 'Only the first row of a duplicated key is compared. Tick "Key is not unique" on the dataset to consolidate them instead.'}</p>`;
}

function pager(d) {
  const pages = Math.max(1, Math.ceil(d.total / d.size));
  if (pages <= 1) return `<div class="pager muted small">${plural(d.total, 'row')}</div>`;
  return `<div class="pager"><button type="button" class="btn small ghost" data-page="0" ${d.page === 0 ? 'disabled' : ''}>« First</button>
    <button type="button" class="btn small ghost" data-page="${d.page - 1}" ${d.page === 0 ? 'disabled' : ''}>‹ Previous</button>
    <span class="small">Page ${d.page + 1} of ${fmtInt(pages)} · ${plural(d.total, 'row')}</span>
    <button type="button" class="btn small ghost" data-page="${d.page + 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Next ›</button>
    <button type="button" class="btn small ghost" data-page="${pages - 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Last »</button></div>`;
}

// ================================================================ row detail: what changed and why
async function fetchRow(job, feed, rawKey) {
  const first = String(rawKey).split(SEP)[0];
  for (const q of [{tab: 'issues'}, {tab: 'compare', filter: 'equal'}]) {
    const d = await api(`/jobs/${job.id}/rows` + qs({feed, ...q, search: first, size: 1000}));
    const r = d.rows.find(x => x.rawKey === rawKey);
    if (r) return {row: r, columns: d.columns, keyColumns: d.keyColumns};
  }
  return null;
}

async function showRow(job, seq) {
  const fid = CUR.f, key = CUR.k;
  const fname = feedName(job, fid);
  const [found, exp] = await Promise.all([fetchRow(job, fid, key).catch(() => null),
    api(`/jobs/${job.id}/explain` + qs({feed: fid, key}))]);
  if (seq !== renderSeq) return;
  const r = found && found.row;
  const status = r ? r.status : (exp.status === 'EQUAL' ? 'MATCH' : exp.status);
  const keyCols = (feedOf(job, fid) || {}).keyColumns || [];
  const keyVals = exp.key || String(key).split(SEP);
  const changes = exp.changes || [];
  const rootCauses = exp.rootCauses || [];
  const chainLinks = (exp.links || []).filter(le => { const l = linkOf(job, le.link); return l && !isLookup(job, l); });
  const usedBy = exp.usedBy || [];
  const warnings = usedBy.filter(u => u.warning);
  const subjStep = {feed: fid, feedName: feedOf(job, fid).name, key: dispKey(keyVals), rawKey: key, status: exp.status, changes};
  // headline sentence
  let headline = '';
  if (status === 'ONLY_A') headline = `This ${esc(fname.toLowerCase())} row is in the baseline but missing from the test run.`;
  else if (status === 'ONLY_B') headline = `This ${esc(fname.toLowerCase())} row is new in the test run.`;
  else if (status === 'MATCH') headline = `This row is the same in both runs.`;
  else if (rootCauses.length) {
    const roots = [...new Map(rootCauses.map(ch => { const s = ch.steps[ch.steps.length - 1]; return [s.feed + SEP + s.rawKey, s]; })).values()];
    headline = `${plural(changes.length, 'field')} changed. Traced to ${roots.map(s => `<b>${esc(feedName(job, s.feed))} ${esc(s.key)}</b> (${esc((s.changes || []).map(c => c.column).join(', ') || statusTxt(s.status))})`).join(' and ')}.`;
  } else if (chainLinks.some(le => le.drivers && le.drivers.length)) {
    headline = `${plural(changes.length, 'field')} changed. See below how the linked ${chainLinks.map(le => esc(feedName(job, le.feed).toLowerCase())).join(', ')} explain it.`;
  } else if (changes.length) headline = `${plural(changes.length, 'field')} changed, and none of the reference data it uses changed: the change comes from this row's own inputs or calculation.`;

  app.innerHTML = `
    ${crumbs(job)}
    <div class="pagehead"><div><h1>${esc(fname)} ${esc(dispKey(keyVals))} <span class="badge ${status}">${statusTxt(status)}</span></h1>
      <div class="sub">${keyCols.map((k, i) => `${esc(k)} = <b>${esc(keyVals[i])}</b>`).join(' · ')}</div></div>
      <div class="row" style="margin:0"><a class="btn ghost" href="${esc(hashFrom({v: 'feed', f: fid, view: {tab: status === 'ONLY_A' ? 'onlyA' : status === 'ONLY_B' ? 'onlyB' : status === 'MATCH' ? 'equal' : 'changed', q: keyVals[0]}}))}">Show in ${esc(fname.toLowerCase())} grid</a></div></div>
    ${warnings.map(u => `<div class="warnbox" role="alert"><b>Possible stale data.</b> ${esc(u.warning)}
      <a href="${esc(hashFrom({v: 'feed', f: u.feed, l: u.link, d: u.direction, g: u.groups, view: {tab: 'all'}}))}">See the ${fmtInt(u.rowsA)} ${esc(feedName(job, u.feed).toLowerCase())} rows</a></div>`).join('')}
    ${headline ? `<div class="infobox">${headline}</div>` : ''}
    <div class="grid-60">
      <section class="panel" aria-labelledby="h-chg"><div class="panel-h"><h2 id="h-chg">${status === 'DIFF' ? 'What changed' : 'Values'}</h2>
        ${r && r.cells ? '<label class="small"><input type="checkbox" id="allf"> show all fields</label>' : ''}</div>
        <div id="fields"></div></section>
      <section class="panel" aria-labelledby="h-lnk"><div class="panel-h"><h2 id="h-lnk">Linked data</h2></div>
        <p class="small muted">Follow a link to see the related rows and their differences. A row can link to several datasets: pick the one to follow.</p>
        ${r ? linkList(job, r) : '<div class="small muted">Links are not available for this row.</div>'}
        ${usedBy.length ? `<h3 style="margin-top:14px">Used by</h3>${usedBy.map(u => `<div class="small" style="margin-bottom:6px">
          <a href="${esc(hashFrom({v: 'feed', f: u.feed, l: u.link, d: u.direction, g: u.groups, view: {tab: u.issues ? '' : 'all'}}))}">${plural(Math.max(u.rowsA, u.rowsB), feedName(job, u.feed).toLowerCase() + ' row')}</a>
          (${esc(u.label || '')}), <span class="${u.changedReferencing ? 'worse' : ''}">${fmtInt(u.changedReferencing)} changed</span>
          ${u.warning ? '<span class="badge STALE">possibly stale</span>' : ''}
          <div>${(u.samples || []).slice(0, 12).map(s => `<a class="chip" href="${esc(hashFrom({v: 'row', f: u.feed, k: s.key.join(SEP)}))}" title="${esc(s.status)}">${esc(dispKey(s.key))}${s.status !== 'EQUAL' ? ' •' : ''}</a>`).join('')}</div></div>`).join('')}` : ''}
      </section>
    </div>
    ${status !== 'MATCH' ? `<section class="panel" aria-labelledby="h-rc"><div class="panel-h"><h2 id="h-rc">Why did it change?</h2></div>
      ${rootCauses.length ? `<h3>Changed reference data this row uses</h3>
        <p class="small muted">Each path starts at this row and follows its links to the reference row that changed (highlighted).</p>
        ${rootCauses.map(ch => `<div class="chain">${stepBox(job, subjStep, 'subject')}${ch.steps.map((s, j) => linkArrow(linkLabel(job, j ? ch.steps[j - 1].feed : fid, s.feed)) + stepBox(job, s, j === ch.steps.length - 1 ? 'root' : '')).join('')}</div>`).join('')}` : ''}
      ${chainLinks.length ? `<h3 style="margin-top:12px">Explained by linked rows</h3><div id="rwhy"></div>` : ''}
      <div id="upstream"></div>
      ${!rootCauses.length && !chainLinks.length ? `<div class="empty">${status === 'DIFF' ? 'No linked dataset of this row changed. The difference comes from the row itself (its own inputs or calculation).' : 'Nothing to trace for a row that exists on one side only. Check the linked data on the right.'}</div>` : ''}
    </section>` : ''}`;
  // fields table
  const renderFields = all => {
    const el = $('#fields');
    if (r && r.cells) {
      const rows = found.columns.map((c, i) => ({c, cell: r.cells[i]})).filter(x => all || x.cell.m);
      el.innerHTML = rows.length ? `<table><thead><tr><th>Field</th><th class="num">Baseline (A)</th><th class="num">Test run (B)</th><th class="num">Change</th><th class="num">%</th><th>Rule</th></tr></thead><tbody>
        ${rows.map(({c, cell}) => { const t = tone(c.name, cell.d); return `<tr><td><b>${esc(c.name)}</b></td>
          <td class="${c.numeric ? 'num' : ''}">${esc(c.numeric ? fmtN(cell.a) : cell.a)}</td>
          <td class="${c.numeric ? 'num' : ''} ${cell.m ? 'cell-diff' : ''}"><b>${esc(c.numeric ? fmtN(cell.b) : cell.b)}</b></td>
          <td class="num ${t}">${cell.d != null ? arrow(cell.d) + ' ' + esc(fmtD(cell.d)) : cell.m ? 'changed' : (cell.a !== cell.b ? '<span class="within">within tolerance</span>' : '')}</td>
          <td class="num ${t}">${cell.p != null ? esc(fmtP(cell.p)) : ''}</td><td class="small muted">${esc(c.rule)}</td></tr>`; }).join('')}
        </tbody></table>` : '<div class="empty">No field differs.</div>';
    } else if (r && r.row) {
      el.innerHTML = `<p class="small muted">${status === 'ONLY_A' ? 'Values in the baseline (A):' : 'Values in the test run (B):'}</p><dl class="kv">${(r.row || []).map((x, i) => `<dt>${esc((FV && FV.headers || [])[i] || 'column ' + (i + 1))}</dt><dd>${esc(x)}</dd>`).join('')}</dl>`;
      loadSideHeaders(job, fid, status, r, el);
    } else if (changes.length) {
      el.innerHTML = `<div class="small">${changeList(changes, 50)}</div>`;
    } else el.innerHTML = '<div class="empty">Row details are not stored for this key.</div>';
  };
  renderFields(false);
  upstreamEffect(job, fid, exp, seq);
  if ($('#allf')) $('#allf').onchange = e => renderFields(e.target.checked);
  if (chainLinks.length) whyBlock($('#rwhy'), job, {feed: fid, key, label: fname + ' ' + dispKey(keyVals)}, {explain: {...exp, links: chainLinks}, openFirst: true});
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
    const m = rec.column, own = exp.deltas && exp.deltas[m] != null ? +exp.deltas[m] : (exp.status === 'ONLY_A' || exp.status === 'ONLY_B' ? null : 0);
    let mine = own;
    if (mine == null) { const d = le.drivers.find(d => (d.samples || []).some(k => k.join(SEP) === CUR.k)); mine = d ? null : 0; }
    const pd = +rec.parentDelta || 0;
    parts.push(`<div class="chain">${stepBox(job, {feed: fid, feedName: feedOf(job, fid).name, key: dispKey(exp.key), rawKey: CUR.k, status: exp.status, changes: []}, 'subject')}
      ${linkArrow('rolls up into')}
      <div class="step"><div class="f">${esc(feedName(job, u.feed))}</div><a class="key" href="${esc(hashFrom({v: 'row', f: u.feed, k: u.groups[0]}))}">${esc(dispKey(u.groups[0]))}</a>
        <div class="ch"><span class="muted">${esc(m)}</span> <b class="${tone(m, pd)}">${fmtD(pd)}</b> in total${mine != null && pd ? `; this row ${fmtD(mine)} (<b>${fmtN(100 * mine / pd, 1)}%</b> of it)` : ''}</div></div></div>`);
  }
  const el = $('#upstream');
  if (el && parts.length) el.innerHTML = `<h3 style="margin-top:12px">Effect on the rows it rolls up into</h3>${parts.join('')}`;
}

/** One-sided rows come without headers from the explain call; fetch them from the onlyA/onlyB page. */
async function loadSideHeaders(job, fid, status, r, el) {
  try {
    const d = await api(`/jobs/${job.id}/rows` + qs({feed: fid, tab: status === 'ONLY_A' ? 'onlyA' : 'onlyB', size: 1}));
    const hdr = d.headers || [];
    el.innerHTML = `<p class="small muted">${status === 'ONLY_A' ? 'Values in the baseline (A); there is no matching row in the test run.' : 'Values in the test run (B); there is no matching row in the baseline.'}</p>
      <dl class="kv">${r.row.map((x, i) => `<dt>${esc(hdr[i] || 'column ' + (i + 1))}</dt><dd>${esc(isNum(x) && !/_id$|date/i.test(hdr[i] || '') ? fmtN(x) : x)}</dd>`).join('')}</dl>`;
  } catch { /* keep generic labels */ }
}

function linkLabel(job, from, to) {
  const l = job.links.find(x => x.from === from && x.to === to);
  return l ? (l.fromColumns.join('+')) : 'uses';
}

function linkList(job, r) {
  const links = r.links || [];
  if (!links.length) return '<div class="small muted">This dataset has no links.</div>';
  return `<table><tbody>${links.map(lk => {
    const node = {v: 'feed', f: lk.feed, l: lk.link, d: lk.direction, g: lk.groups, n: lk.issues ? (lk.rowsA <= 1 && lk.rowsB <= 1 ? 'changed' : lk.issues + ' with issues') : '', view: {tab: lk.issues ? '' : 'all'}};
    const disp = (lk.display || []).map(dispKey);
    const single = lk.rowsA <= 1 && lk.rowsB <= 1 && disp.length === 1;
    const rowHref = single ? hashFrom({v: 'row', f: lk.feed, k: lk.groups[0]}) : null;
    return `<tr><td>${lk.direction === 'down' ? '▸' : '▴'}</td>
      <td class="wrap"><b>${esc(lk.label || feedName(job, lk.feed))}</b><div class="small muted">${esc(feedName(job, lk.feed))} ${esc(disp.slice(0, 4).join(', '))}${disp.length > 4 ? ' …' : ''}</div></td>
      <td class="num small">${single ? '' : `${fmtInt(lk.rowsA)} / ${fmtInt(lk.rowsB)} rows`}</td>
      <td class="small ${lk.issues ? 'worse' : 'better'}">${lk.issues ? (single ? 'changed' : fmtInt(lk.issues) + ' with issues') : 'all match'}</td>
      <td class="nowrap">${single && lk.issues ? `<a class="btn small ghost" href="${esc(rowHref)}">Why?</a> ` : ''}<a class="btn small" href="${esc(hashFrom(node))}">Open</a></td></tr>`;
  }).join('')}</tbody></table>`;
}

// ================================================================ reference data impact
async function showImpact(job, seq) {
  const fid = CUR.f, fname = feedName(job, fid);
  const rows = await api(`/jobs/${job.id}/impact` + qs({feed: fid, limit: 1000}));
  if (seq !== renderSeq) return;
  const users = [...new Set(job.links.filter(l => l.to === fid).map(l => feedName(job, l.from).toLowerCase()))];
  const isStale = r => (r.usedBy || []).some(u => u.warning);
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
      <div class="card ${nStale ? 'bad' : 'good'}"><div class="v">${fmtInt(nStale)}</div><div class="l">Possibly stale: users did not change</div></div>
    </div>
    ${nStale ? `<div class="warnbox"><b>${plural(nStale, fname.toLowerCase() + ' row')} changed but nothing that uses ${nStale === 1 ? 'it' : 'them'} changed.</b>
      If the change should affect exposures or RWA, the dependent rows were probably not recalculated in the test run.</div>` : ''}
    <section class="panel">
      <div class="filters">
        <label class="f">Show<select id="i-f"><option value="">All changed rows</option><option value="stale">Possibly stale only</option><option value="used">Used by changed rows</option></select></label>
        <label class="f">Search<input type="text" id="i-q" placeholder="key or column"></label>
      </div>
      <div id="itable"></div>
    </section>`;
  const render = () => {
    const list = rows.filter(r => (!filter || (filter === 'stale' ? isStale(r) : +r.referencingChanged > 0))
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
          <td>${st ? '<span class="badge STALE">possibly stale</span>' : +r.referencingRows === 0 ? '<span class="muted small">not used</span>' : '<span class="badge MATCH">users changed</span>'}</td>
          <td class="nowrap">${usersNode ? `<a class="btn small ghost" href="${esc(hashFrom(usersNode))}">Rows using it</a>` : ''}</td></tr>`;
      }).join('')}</tbody></table></div>` : '<div class="empty">Nothing to show.</div>';
    $$('#itable tr[data-row]').forEach(tr => tr.onclick = e => { if (!e.target.closest('a,button')) location.hash = tr.dataset.row; });
  };
  $('#i-f').onchange = e => { filter = e.target.value; render(); };
  let t; $('#i-q').oninput = e => { clearTimeout(t); t = setTimeout(() => { search = e.target.value.toLowerCase(); render(); }, 200); };
  render();
}

// ================================================================ history & saved feeds
async function showHistory() {
  app.innerHTML = '<div class="loading">Loading…</div>';
  let jobs;
  try { jobs = await api('/jobs'); } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)}</div>`; return; }
  app.innerHTML = `<div class="pagehead"><div><h1>Reconciliations</h1><div class="sub">Baseline (A) vs test run (B) comparisons, newest first.</div></div>
      <div class="row" style="margin:0"><a class="btn" href="#/new">New reconciliation</a></div></div>
    <div class="panel">${jobs.length ? `<table><thead><tr><th>Name</th><th>Run</th><th>Datasets</th><th>Started</th><th></th></tr></thead><tbody>
    ${jobs.slice().sort((a, b) => String(b.created).localeCompare(String(a.created))).map(j => `<tr class="clickable" tabindex="0" data-id="${esc(j.id)}"><td><a href="#/job/${esc(j.id)}">${esc(j.name || '(unnamed)')}</a></td><td><span class="badge ${j.status}">${j.status}</span></td>
      <td class="wrap">${(j.feeds || []).map(f => `<span class="chip">${esc(pretty(f.name || f.id))} ${f.status ? `<span class="badge ${f.status}">${f.status}</span>` : ''}</span>`).join(' ')}</td>
      <td>${esc(new Date(j.created).toLocaleString(LOCALE))}</td><td class="muted small mono">${esc(j.id)}</td></tr>`).join('')}</tbody></table>`
    : `<div class="empty"><p>No reconciliations yet.</p><p><a class="btn" href="#/new">Set one up</a> or click <b>Run demo</b> above to try the Basel sample (portfolio → trades → collateral → securities).</p></div>`}</div>`;
  $$('tr[data-id]').forEach(tr => {
    tr.onclick = () => location.hash = '#/job/' + tr.dataset.id;
    tr.onkeydown = e => { if (e.key === 'Enter') location.hash = '#/job/' + tr.dataset.id; };
  });
}

function ruleChips(f) {
  return Object.entries(f.columns || {}).map(([k, r]) => `<span class="chip">${esc(k)}: ${esc(String(r.type).toLowerCase())}${r.type === 'NUMERIC'
    ? (r.ignoreDecimals ? ', ignore decimals' : ' ±' + (r.tolerance || 0) + (r.tolerancePct != null ? ' / ' + r.tolerancePct + '%' : '') + (r.round != null ? ', round ' + r.round : ''))
    : (r.caseInsensitive ? ', case-insensitive' : '')}${r.aggregate && r.aggregate !== 'AUTO' ? ', ' + r.aggregate.toLowerCase() : ''}</span>`).join('');
}

async function showFeeds() {
  const feeds = await api('/feeds').catch(() => []);
  app.innerHTML = `<div class="pagehead"><div><h1>Saved feeds</h1><div class="sub">Dataset definitions (format, key, column rules) you can pick when setting up a reconciliation.</div></div></div>
    <div class="panel">${feeds.length ? `<table><thead><tr><th>Name</th><th>Delimiter</th><th>Key</th><th>Duplicates</th><th>Not compared</th><th>Column rules</th><th></th></tr></thead><tbody>
    ${feeds.map(f => `<tr><td><b>${esc(f.name)}</b></td><td>${esc(f.delimiter === '\t' ? 'TAB' : f.delimiter)}</td><td>${esc((f.keyColumns || []).join(' + '))}</td>
      <td>${f.allowDuplicateKeys ? 'consolidated' : 'unique key'}</td><td class="wrap">${esc((f.ignoreColumns || []).join(', '))}</td><td class="wrap">${ruleChips(f)}</td>
      <td><button type="button" class="btn small danger" data-del="${esc(f.name)}">Delete</button></td></tr>`).join('')}</tbody></table>`
    : '<div class="empty">No saved feeds yet. Use “Save feed definition” in the setup wizard.</div>'}</div>`;
  $$('[data-del]').forEach(b => b.onclick = async () => {
    if (!confirm('Delete saved feed "' + b.dataset.del + '"?')) return;
    try { await api('/feeds/' + encodeURIComponent(b.dataset.del), {method: 'DELETE'}); showFeeds(); } catch (e) { toast(e.message, true); }
  });
}

// ================================================================ setup wizard
const TYPES = ['TEXT', 'NUMERIC', 'IGNORE'];
const AGG_NUM = [['AUTO', 'Sum (default)'], ['SUM', 'Sum'], ['AVG', 'Average'], ['MIN', 'Min'], ['MAX', 'Max'], ['SET', 'Set of values'], ['FIRST', 'First row']];
const AGG_TXT = [['AUTO', 'Set of values (default)'], ['SET', 'Set of values'], ['FIRST', 'First row']];
let S = null;          // wizard state
let savedFeeds = [];
let uidSeq = 0;

function newFeed() {
  return {uid: ++uidSeq, id: '', cfg: {name: '', delimiter: 'auto', sheet: '', keyColumns: [], allowDuplicateKeys: false, defaultType: 'TEXT', defaultTolerance: 0,
    trim: true, caseInsensitive: false, ignoreColumns: [], columns: {}}, a: null, b: null};
}
const feedIdOf = F => (F.id || F.cfg.name || 'feed' + F.uid).trim().replace(/[^A-Za-z0-9_-]/g, '_');

async function showSetup(editJobId) {
  S = {name: '', step: 1, feeds: [newFeed()], links: [], sel: 0, editOf: editJobId, tried: false};
  app.innerHTML = '<div class="loading">Loading…</div>';
  savedFeeds = await api('/feeds').catch(() => []);
  if (editJobId) {
    try {
      const j = await loadJob(editJobId, true);
      const s = j.setup;
      S.name = s.name || '';
      S.feeds = [];
      for (const f of s.feeds || []) {
        const F = newFeed();
        F.id = f.id;
        F.cfg = normaliseCfg(JSON.parse(JSON.stringify(f.config)));
        const q = qs({delimiter: F.cfg.delimiter || 'auto', sheet: F.cfg.sheet || ''});
        [F.a, F.b] = await Promise.all([api('/uploads/' + f.baseline + '/preview' + q).catch(() => null), api('/uploads/' + f.testrun + '/preview' + q).catch(() => null)]);
        S.feeds.push(F);
      }
      if (!S.feeds.length) S.feeds = [newFeed()];
      S.links = (s.links || []).map(l => ({from: l.from, to: l.to, fromColumns: [...l.fromColumns], toColumns: [...l.toColumns], label: l.label || ''}));
    } catch (e) { toast('Could not load the earlier setup: ' + e.message, true); }
  }
  renderSetup();
}

function normaliseCfg(c) {
  c.columns = c.columns || {}; c.ignoreColumns = c.ignoreColumns || []; c.keyColumns = c.keyColumns || [];
  const map = {',': 'comma', '|': 'pipe', '\t': 'tab', ';': 'semicolon'};
  if (map[c.delimiter]) c.delimiter = map[c.delimiter];
  if (!c.delimiter) c.delimiter = 'auto';
  return c;
}

// ---- validation
function feedIssues(F, i) {
  const out = [], n = F.cfg.name || 'Dataset ' + (i + 1);
  if (!F.cfg.name) out.push(`Dataset ${i + 1}: give it a name`);
  if (!F.a) out.push(`${n}: upload the baseline (A) file`);
  if (!F.b) out.push(`${n}: upload the test run (B) file`);
  if (F.a && F.b && !F.cfg.keyColumns.length) out.push(`${n}: tick at least one key column`);
  const missing = F.cfg.keyColumns.filter(k => (F.a && !F.a.headers.includes(k)) || (F.b && !F.b.headers.includes(k)));
  if (missing.length) out.push(`${n}: key column ${missing.join(', ')} is not in both files`);
  const id = feedIdOf(F);
  if (S.feeds.filter(x => feedIdOf(x) === id).length > 1) out.push(`${n}: another dataset has the same id "${id}"`);
  return out;
}
function linkIssues(L, i) {
  const out = [], n = `Link ${i + 1}`;
  const A = S.feeds.find(F => feedIdOf(F) === L.from), B = S.feeds.find(F => feedIdOf(F) === L.to);
  if (!A || !B) out.push(`${n}: pick both datasets`);
  else if (A === B) out.push(`${n}: a dataset cannot link to itself`);
  if (!L.fromColumns.length || L.fromColumns.some(c => !c)) out.push(`${n}: pick the column(s) on the "from" dataset`);
  if (L.fromColumns.length !== L.toColumns.length || L.toColumns.some(c => !c)) out.push(`${n}: pick one "to" column for each "from" column`);
  return out;
}
function allIssues() {
  return {feeds: S.feeds.flatMap(feedIssues), links: S.links.flatMap(linkIssues)};
}

// ---- layout
function renderSetup() {
  const iss = allIssues();
  const steps = [['Datasets', iss.feeds.length === 0], ['Links between datasets', iss.links.length === 0], ['Review and run', false]];
  app.innerHTML = `
    <div class="pagehead"><div><h1>${S.editOf ? 'Edit rules and re-run' : 'New reconciliation'}</h1>
      <div class="sub">${S.editOf ? 'The files from the earlier run are reused. Upload new ones only to replace them.' : 'Compare a baseline run (A) with a test run (B) of one or more linked datasets.'}</div></div></div>
    <div class="panel"><div class="row" style="margin:0">
      <label class="f req" style="flex:1"><span>Reconciliation name</span><input type="text" id="r-name" placeholder="e.g. Basel RWA regression 2026-12-05" value="${esc(S.name)}"></label>
    </div></div>
    <div class="stepper" role="tablist" aria-label="Setup steps">${steps.map(([l, ok], i) => `<button type="button" role="tab" data-step="${i + 1}" class="${S.step === i + 1 ? 'on' : ''} ${ok && S.step !== i + 1 ? 'ok' : ''}" aria-selected="${S.step === i + 1}">
      <span class="no">${ok && S.step !== i + 1 ? '✓' : i + 1}</span>${l}</button>`).join('')}</div>
    <div id="step"></div>`;
  $('#r-name').oninput = e => S.name = e.target.value;
  $$('[data-step]').forEach(b => b.onclick = () => { S.step = +b.dataset.step; renderSetup(); });
  if (S.step === 1) renderFeedsStep();
  else if (S.step === 2) renderLinksStep();
  else renderReviewStep();
}

function navButtons(prev, next) {
  return `<div class="row" style="margin-top:12px">${prev ? `<button type="button" class="btn ghost" data-nav="${prev}">‹ Back</button>` : ''}<span class="spacer"></span>
    ${next ? `<button type="button" class="btn" data-nav="${next}">Next ›</button>` : ''}</div>`;
}
function bindNav() { $$('[data-nav]').forEach(b => b.onclick = () => { S.step = +b.dataset.nav; renderSetup(); window.scrollTo(0, 0); }); }

// ---- step 1: datasets
function renderFeedsStep() {
  const el = $('#step');
  if (S.sel >= S.feeds.length) S.sel = S.feeds.length - 1;
  el.innerHTML = `
    <div class="feedtabs" role="tablist" aria-label="Datasets">${S.feeds.map((F, i) => {
      const iss = feedIssues(F, i);
      return `<button type="button" role="tab" class="feedtab ${i === S.sel ? 'on' : ''}" data-sel="${i}" aria-selected="${i === S.sel}">
        <b>${i + 1}. ${esc(F.cfg.name || 'New dataset')}</b><div class="st ${iss.length ? 'bad' : ''}">${iss.length ? plural(iss.length, 'thing') + ' to fix' : 'ready · key ' + esc(F.cfg.keyColumns.join('+'))}</div></button>`;
    }).join('')}
      <button type="button" class="btn ghost" id="addfeed">+ Add dataset</button></div>
    <p class="small muted" style="margin-top:-4px">Add datasets from the top level down, e.g. portfolio → trades → collateral → securities, plus any reference data (accounts, FX rates). The first dataset is where results start.</p>
    <div id="feed"></div>
    ${navButtons(0, 2)}`;
  $$('[data-sel]').forEach(b => b.onclick = () => { S.sel = +b.dataset.sel; renderFeedsStep(); });
  $('#addfeed').onclick = () => { S.feeds.push(newFeed()); S.sel = S.feeds.length - 1; renderFeedsStep(); };
  bindNav();
  renderFeed(S.feeds[S.sel]);
}

function delimOptions(v) {
  const opts = [['auto', 'Auto-detect'], ['comma', 'Comma ,'], ['pipe', 'Pipe |'], ['tab', 'Tab'], ['semicolon', 'Semicolon ;']];
  const custom = !opts.some(o => o[0] === v);
  return opts.map(o => `<option value="${o[0]}" ${o[0] === v ? 'selected' : ''}>${o[1]}</option>`).join('')
    + `<option value="__custom" ${custom ? 'selected' : ''}>Other…</option>`;
}

function renderFeed(F) {
  const el = $('#feed');
  const c = F.cfg;
  const idx = S.feeds.indexOf(F);
  const customDelim = !['auto', 'comma', 'pipe', 'tab', 'semicolon'].includes(c.delimiter);
  const iss = S.tried ? feedIssues(F, idx) : [];
  el.innerHTML = `<div class="panel">
    <div class="panel-h"><h2>Dataset ${idx + 1}${c.name ? ': ' + esc(c.name) : ''}</h2>
      ${S.feeds.length > 1 ? '<button type="button" class="btn small danger" id="rmfeed">Remove this dataset</button>' : ''}</div>
    <div class="row">
      <label class="f">Start from a saved feed<select class="saved"><option value="">— none —</option>
        ${savedFeeds.map(f => `<option ${f.name === c.name ? 'selected' : ''}>${esc(f.name)}</option>`).join('')}</select></label>
      <label class="f req"><span>Name</span><input type="text" class="fname ${S.tried && !c.name ? 'invalid' : ''}" value="${esc(c.name)}" placeholder="e.g. basel_trades"></label>
      <label class="f" title="Short id used in links and URLs">Id<input type="text" class="fid" size="12" value="${esc(F.id)}" placeholder="${esc(feedIdOf(F))}"></label>
      <label class="f">Delimiter<select class="delim">${delimOptions(c.delimiter)}</select></label>
      <label class="f ${customDelim ? '' : 'hide'} cdelim-w">Custom delimiter<input type="text" class="cdelim" size="4" value="${customDelim ? esc(c.delimiter) : ''}"></label>
      <label class="f">Excel sheet<input type="text" class="sheet" size="12" value="${esc(c.sheet || '')}" placeholder="first sheet"></label>
    </div>
    <div class="row">${fileBox('a', 'Baseline (A)', F.a)}${fileBox('b', 'Test run (B)', F.b)}</div>
    <div class="row">
      <label class="f">Columns without a rule are compared as<select class="dtype">${TYPES.slice(0, 2).map(t => `<option ${t === c.defaultType ? 'selected' : ''}>${t}</option>`).join('')}</select></label>
      <label class="f">Default numeric tolerance<input type="number" step="any" min="0" class="dtol" value="${c.defaultTolerance || 0}"></label>
      <label><input type="checkbox" class="dci" ${c.caseInsensitive ? 'checked' : ''}> Text case-insensitive by default</label>
      <label><input type="checkbox" class="dtrim" ${c.trim !== false ? 'checked' : ''}> Trim spaces</label>
    </div>
    <div class="row"><label title="When many rows share the same key, they are folded into one row per key before comparing">
      <input type="checkbox" class="dups" ${c.allowDuplicateKeys ? 'checked' : ''}> <b>Key is not unique</b>: consolidate rows that share a key
      <span class="muted small">(text columns become a set of distinct values, numbers are summed/averaged/etc., and the row count per key is compared)</span></label></div>
    ${iss.length ? `<ul class="issues">${iss.map(x => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
    <div class="cols"></div>
    <div class="row" style="margin-top:10px"><button type="button" class="btn ghost savefeed">Save feed definition</button>
      <span class="muted small">Saves name, delimiter, key and column rules so the dataset can be picked next time.</span></div>
  </div>`;
  const q = s => $(s, el);
  if (q('#rmfeed')) q('#rmfeed').onclick = () => {
    if (!confirm('Remove dataset "' + (c.name || idx + 1) + '" and its links?')) return;
    const id = feedIdOf(F);
    S.feeds.splice(idx, 1);
    S.links = S.links.filter(l => l.from !== id && l.to !== id);
    renderFeedsStep();
  };
  q('.saved').onchange = e => {
    const f = savedFeeds.find(x => x.name === e.target.value);
    if (f) { F.cfg = normaliseCfg(JSON.parse(JSON.stringify(f))); refreshPreviews(F); }
  };
  const retab = () => { const t = $(`.feedtab[data-sel="${idx}"] b`); if (t) t.textContent = (idx + 1) + '. ' + (c.name || 'New dataset'); };
  q('.fname').oninput = e => { const old = feedIdOf(F); c.name = e.target.value; renameFeedId(old, feedIdOf(F)); retab(); };
  q('.fid').onchange = e => { const old = feedIdOf(F); F.id = e.target.value.trim(); renameFeedId(old, feedIdOf(F)); };
  q('.delim').onchange = e => {
    const v = e.target.value;
    q('.cdelim-w').classList.toggle('hide', v !== '__custom');
    if (v !== '__custom') { c.delimiter = v; refreshPreviews(F); }
  };
  q('.cdelim').onchange = e => { c.delimiter = e.target.value || 'auto'; refreshPreviews(F); };
  q('.sheet').onchange = e => { c.sheet = e.target.value; refreshPreviews(F); };
  q('.dtype').onchange = e => { c.defaultType = e.target.value; renderCols(F); };
  q('.dtol').onchange = e => c.defaultTolerance = Math.max(0, +e.target.value || 0);
  q('.dci').onchange = e => c.caseInsensitive = e.target.checked;
  q('.dtrim').onchange = e => c.trim = e.target.checked;
  q('.dups').onchange = e => { c.allowDuplicateKeys = e.target.checked; renderCols(F); };
  for (const side of ['a', 'b']) {
    q('.up-' + side).onchange = e => upload(F, side, e.target.files[0]);
    q('.sp-' + side).onclick = () => serverFile(F, side, q('.sv-' + side).value);
  }
  q('.savefeed').onclick = async () => {
    try {
      if (!c.name) throw new Error('Give the dataset a name first');
      await postJson('/feeds', feedPayload(F));
      savedFeeds = await api('/feeds');
      toast('Saved feed "' + c.name + '"');
    } catch (e) { toast(e.message, true); }
  };
  renderCols(F);
}

function renameFeedId(oldId, newId) {
  if (oldId === newId) return;
  S.links.forEach(l => { if (l.from === oldId) l.from = newId; if (l.to === oldId) l.to = newId; });
}

function fileBox(side, label, p) {
  return `<div class="file ${p ? 'ok' : ''}"><div class="muted small">${label}</div>
    ${p ? `<div class="name">${esc(p.fileName)}</div><div class="muted small">${fmtN(p.bytes / 1024, 1)} KB · ${p.headers.length} columns
      ${p.excel ? ' · Excel' : ' · delimiter ' + esc(p.delimiter === '\t' ? 'TAB' : p.delimiter)}</div>` : '<div class="muted">No file yet</div>'}
    <input type="file" class="up-${side}" aria-label="Upload ${label} file" accept=".csv,.txt,.dat,.psv,.tsv,.xlsx,.xls,.xlsm">
    <details class="small" style="margin-top:4px"><summary class="muted">or use a file on the server / shared path</summary>
      <div class="row center" style="margin:4px 0 0"><input type="text" class="sv-${side}" size="30" placeholder="path under the server input folder" aria-label="Server file path for ${label}">
      <button type="button" class="btn small ghost sp-${side}">Use</button></div></details></div>`;
}

async function afterFile(F, side, p) {
  F[side] = p;
  if (!F.cfg.name) {
    F.cfg.name = p.fileName.replace(/\.[^.]+$/, '').replace(/[_-]?(baseline|testrun|test_run|test|base|prod|uat|a|b)$/i, '');
  }
  guessRules(F);
  renderFeedsStep();
}

async function upload(F, side, file) {
  if (!file) return;
  const fd = new FormData();
  fd.append('file', file);
  fd.append('delimiter', F.cfg.delimiter);
  if (F.cfg.sheet) fd.append('sheet', F.cfg.sheet);
  toast('Uploading ' + file.name + '…');
  try { await afterFile(F, side, await api('/uploads', {method: 'POST', body: fd})); } catch (e) { toast('Upload failed: ' + e.message, true); }
}

async function serverFile(F, side, path) {
  if (!path) { toast('Enter a path first', true); return; }
  try { await afterFile(F, side, await postJson('/uploads/server-file', {path, delimiter: F.cfg.delimiter, sheet: F.cfg.sheet || ''})); }
  catch (e) { toast(e.message, true); }
}

async function refreshPreviews(F) {
  for (const side of ['a', 'b']) {
    if (!F[side]) continue;
    try { F[side] = await api('/uploads/' + F[side].uploadId + '/preview' + qs({delimiter: F.cfg.delimiter, sheet: F.cfg.sheet || ''})); }
    catch (e) { toast(e.message, true); }
  }
  renderFeedsStep();
}

function allColumns(F) {
  const cols = [];
  for (const p of [F.a, F.b]) if (p) for (const h of p.headers) if (!cols.includes(h)) cols.push(h);
  return cols;
}

function guessRules(F) {
  const c = F.cfg, p = F.a || F.b;
  if (!p) return;
  for (const h of p.headers) {
    if (c.columns[h] || c.ignoreColumns.includes(h) || c.keyColumns.includes(h)) continue;
    if (/^(load_ts|load_time|run_id|batch_id|job_id|timestamp|created_at|updated_at|inserted_at|etl_.*)$/i.test(h)) { c.ignoreColumns.push(h); continue; }
    if (p.looksNumeric[h] && !/(_id|id|_code|code|date|_dt)$/i.test(h)) c.columns[h] = {type: 'NUMERIC', tolerance: c.defaultTolerance || 0};
  }
  if (!c.keyColumns.length) {
    const base = (c.name || '').toLowerCase().replace(/^basel_/, '').replace(/s$/, '');
    const k = p.headers.find(h => h.toLowerCase() === base + '_id') || p.headers.find(h => /^(id|trade_?id|deal_?id|.*_key)$/i.test(h)) || p.headers.find(h => /_id$/i.test(h));
    if (k) c.keyColumns = [k];
  }
}

function ruleOf(c, col) {
  if (c.ignoreColumns.includes(col)) return {type: 'IGNORE'};
  return c.columns[col] || {type: c.defaultType, tolerance: c.defaultTolerance, caseInsensitive: c.caseInsensitive, _default: true};
}

function renderCols(F) {
  const el = $('#feed .cols');
  const cols = allColumns(F);
  const c = F.cfg;
  if (!cols.length) { el.innerHTML = '<div class="infobox small">Upload both files to choose the key and the compare rule of each column.</div>'; return; }
  const sample = (p, h) => { if (!p) return ''; const i = p.headers.indexOf(h); return i < 0 ? '<span class="worse small">missing</span>' : esc(p.rows[0] ? p.rows[0][i] : ''); };
  el.innerHTML = `<h3>Key and column rules</h3><div class="tablewrap" style="max-height:440px"><table class="coltable"><thead><tr>
    <th>Column</th><th>Sample A</th><th>Sample B</th><th>Key</th><th>Compare as</th><th>Tolerance (abs)</th><th>Tolerance %</th><th>Round to dp</th>
    <th>Ignore decimals</th><th>Case-insensitive</th>${c.allowDuplicateKeys ? '<th>Consolidate rows by</th>' : ''}</tr></thead><tbody>
    ${cols.map(h => {
      const r = ruleOf(c, h), key = c.keyColumns.includes(h), num = r.type === 'NUMERIC', txt = r.type === 'TEXT';
      return `<tr data-c="${esc(h)}" class="${key ? 'keyrow' : ''} ${r.type === 'IGNORE' ? 'ign' : ''}">
        <td><b>${esc(h)}</b></td><td>${sample(F.a, h)}</td><td>${sample(F.b, h)}</td>
        <td><input type="checkbox" data-k="key" ${key ? 'checked' : ''} aria-label="${esc(h)} is part of the key"></td>
        <td>${key ? '<span class="muted">join key</span>' : `<select data-k="type" aria-label="Compare ${esc(h)} as">${TYPES.map(t => `<option ${t === r.type ? 'selected' : ''}>${t}</option>`).join('')}</select>`}</td>
        <td>${num && !key ? `<input type="number" step="any" min="0" data-k="tolerance" value="${r.tolerance || 0}" aria-label="Absolute tolerance for ${esc(h)}">` : ''}</td>
        <td>${num && !key ? `<input type="number" step="any" min="0" data-k="tolerancePct" value="${r.tolerancePct ?? ''}" placeholder="off" aria-label="Percent tolerance for ${esc(h)}">` : ''}</td>
        <td>${num && !key ? `<input type="number" step="1" min="0" data-k="round" value="${r.round ?? ''}" placeholder="off" aria-label="Round ${esc(h)} to decimals">` : ''}</td>
        <td>${num && !key ? `<input type="checkbox" data-k="ignoreDecimals" ${r.ignoreDecimals ? 'checked' : ''} aria-label="Ignore decimals of ${esc(h)}">` : ''}</td>
        <td>${txt && !key ? `<input type="checkbox" data-k="caseInsensitive" ${r.caseInsensitive ? 'checked' : ''} aria-label="Case-insensitive ${esc(h)}">` : ''}</td>
        ${c.allowDuplicateKeys ? `<td>${key || r.type === 'IGNORE' ? '' : `<select data-k="aggregate" aria-label="Consolidate ${esc(h)} by">${(num ? AGG_NUM : AGG_TXT).map(([v, l]) => `<option value="${v}" ${(r.aggregate || 'AUTO') === v ? 'selected' : ''}>${l}</option>`).join('')}</select>`}</td>` : ''}</tr>`;
    }).join('')}</tbody></table></div>
    <p class="muted small">Key columns join A and B (tick several for a composite key).${c.allowDuplicateKeys ? ' Rows sharing a key are consolidated first: one distinct value stays as it is, several become a set {x; y} and the sets are compared; numbers use the chosen aggregate; a row_count column is added.' : ''} Tolerance 0 = exact. A number matches if it is within the absolute <i>or</i> the % tolerance. Ignore decimals compares only the whole-number part. IGNORE excludes the column; run/load technical columns (load_ts, run_id, …) are set to IGNORE automatically.</p>`;
  $$('tr[data-c]', el).forEach(tr => {
    const h = tr.dataset.c;
    $$('[data-k]', tr).forEach(inp => inp.onchange = () => {
      const k = inp.dataset.k;
      if (k === 'key') {
        c.keyColumns = inp.checked ? [...c.keyColumns, h] : c.keyColumns.filter(x => x !== h);
        renderCols(F); refreshFeedTab(F); return;
      }
      if (k === 'type') {
        c.ignoreColumns = c.ignoreColumns.filter(x => x !== h);
        if (inp.value === 'IGNORE') { c.ignoreColumns.push(h); delete c.columns[h]; }
        else c.columns[h] = {...(c.columns[h] || {tolerance: c.defaultTolerance}), type: inp.value};
        renderCols(F); return;
      }
      const r = c.columns[h] = {...ruleOf(c, h)};
      delete r._default;
      if (k === 'aggregate') r[k] = inp.value;
      else if (inp.type === 'checkbox') r[k] = inp.checked;
      else r[k] = inp.value === '' ? null : Math.max(0, +inp.value);
      if (k === 'tolerance' && r[k] == null) r[k] = 0;
    });
  });
}
function refreshFeedTab(F) {
  const i = S.feeds.indexOf(F), t = $(`.feedtab[data-sel="${i}"] .st`);
  if (!t) return;
  const iss = feedIssues(F, i);
  t.className = 'st ' + (iss.length ? 'bad' : '');
  t.textContent = iss.length ? plural(iss.length, 'thing') + ' to fix' : 'ready · key ' + F.cfg.keyColumns.join('+');
}

function feedPayload(F) {
  const c = JSON.parse(JSON.stringify(F.cfg));
  for (const k of Object.keys(c.columns)) { delete c.columns[k]._default; if (c.keyColumns.includes(k)) delete c.columns[k]; }
  c.ignoreColumns = c.ignoreColumns.filter(x => !c.keyColumns.includes(x));
  return c;
}

// ---- step 2: links
function suggestLinks() {
  const out = [];
  const has = (L) => S.links.some(l => l.from === L.from && l.to === L.to && sameCols(l.fromColumns, L.fromColumns));
  S.feeds.forEach((X, i) => S.feeds.forEach((Y, j) => {
    if (i >= j) return;
    const cx = allColumns(X), cy = allColumns(Y), kx = X.cfg.keyColumns, ky = Y.cfg.keyColumns;
    let L = null;
    if (ky.length && ky.every(k => cx.includes(k))) L = {from: feedIdOf(X), to: feedIdOf(Y), fromColumns: [...ky], toColumns: [...ky], label: pretty(Y.cfg.name) + ' used'};
    else if (kx.length && kx.every(k => cy.includes(k))) L = {from: feedIdOf(X), to: feedIdOf(Y), fromColumns: [...kx], toColumns: [...kx], label: pretty(Y.cfg.name) + ' in ' + pretty(X.cfg.name).toLowerCase()};
    if (L && !has(L)) out.push(L);
  }));
  return out;
}

function colSelect(F, val, attr) {
  const cols = F ? allColumns(F) : [];
  return `<select ${attr}><option value="">— column —</option>${cols.map(c => `<option ${c === val ? 'selected' : ''}>${esc(c)}</option>`).join('')}</select>`;
}

function renderLinksStep() {
  const el = $('#step');
  const feedOpts = v => `<option value="">— dataset —</option>` + S.feeds.map(F => `<option value="${esc(feedIdOf(F))}" ${feedIdOf(F) === v ? 'selected' : ''}>${esc(F.cfg.name || feedIdOf(F))}</option>`).join('');
  const byId = id => S.feeds.find(F => feedIdOf(F) === id);
  const sugg = suggestLinks();
  el.innerHTML = `<div class="panel">
    <div class="panel-h"><h2>Links between datasets</h2><button type="button" class="btn ghost" id="addlink">+ Add link</button></div>
    <p class="small muted">A link says: a row of the <b>from</b> dataset relates to the rows of the <b>to</b> dataset whose <b>to</b> columns equal its <b>from</b> columns.
      Examples: portfolio.portfolio_id → trades.portfolio_id (a portfolio's trades); trades.collateral_id → collateral.collateral_id (the collateral a trade uses);
      trades.account_id → accounts.account_id; trades.currency → fx_rates.currency. A dataset can link to several reference datasets. Links let you drill from one result to the next and trace root causes.</p>
    ${sugg.length ? `<div class="suggest"><b class="small">Suggested from matching column names:</b> ${sugg.map((L, i) => `<button type="button" class="btn small ghost" data-sugg="${i}">
      + ${esc(byId(L.from).cfg.name)}.${esc(L.fromColumns.join('+'))} → ${esc(byId(L.to).cfg.name)}.${esc(L.toColumns.join('+'))}</button>`).join(' ')}</div>` : ''}
    ${S.links.length ? S.links.map((L, i) => {
      const iss = S.tried ? linkIssues(L, i) : [];
      const n = Math.max(1, L.fromColumns.length);
      return `<div class="linkrow" data-li="${i}">
        <label class="f">From dataset<select data-k="from">${feedOpts(L.from)}</select></label>
        <div class="f colpick"><span class="small muted">From column(s)</span>${Array.from({length: n}, (_, j) => colSelect(byId(L.from), L.fromColumns[j], `data-k="fc" data-j="${j}" aria-label="From column ${j + 1}"`)).join('')}
          <button type="button" class="btn link small" data-k="addcol">+ another column</button></div>
        <label class="f">To dataset<select data-k="to">${feedOpts(L.to)}</select></label>
        <div class="f colpick"><span class="small muted">To column(s)</span>${Array.from({length: n}, (_, j) => colSelect(byId(L.to), L.toColumns[j], `data-k="tc" data-j="${j}" aria-label="To column ${j + 1}"`)).join('')}</div>
        <label class="f">Label (optional)<input type="text" data-k="label" value="${esc(L.label)}" placeholder="e.g. Trades in portfolio"></label>
        <button type="button" class="btn small danger" data-k="rm" aria-label="Remove link ${i + 1}">Remove</button>
        ${iss.length ? `<ul class="issues" style="grid-column:1/-1">${iss.map(x => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
      </div>`;
    }).join('') : '<div class="empty">No links yet. Without links each dataset is compared on its own.</div>'}
  </div>${navButtons(1, 3)}`;
  bindNav();
  $('#addlink').onclick = () => { S.links.push({from: '', to: '', fromColumns: [''], toColumns: [''], label: ''}); renderLinksStep(); };
  $$('[data-sugg]').forEach(b => b.onclick = () => { S.links.push(sugg[+b.dataset.sugg]); renderLinksStep(); });
  $$('.linkrow').forEach(row => {
    const L = S.links[+row.dataset.li];
    $$('[data-k]', row).forEach(inp => {
      const k = inp.dataset.k;
      if (k === 'rm') inp.onclick = () => { S.links.splice(+row.dataset.li, 1); renderLinksStep(); };
      else if (k === 'addcol') inp.onclick = () => { L.fromColumns.push(''); L.toColumns.push(''); renderLinksStep(); };
      else if (k === 'label') inp.oninput = () => L.label = inp.value;
      else inp.onchange = () => {
        if (k === 'from' || k === 'to') {
          L[k] = inp.value;
          // pre-fill columns: lookup the target key, or same-named columns
          const A = byId(L.from), B = byId(L.to);
          if (A && B && L.fromColumns.every(x => !x)) {
            const ky = B.cfg.keyColumns, kx = A.cfg.keyColumns;
            if (ky.length && ky.every(c => allColumns(A).includes(c))) { L.fromColumns = [...ky]; L.toColumns = [...ky]; }
            else if (kx.length && kx.every(c => allColumns(B).includes(c))) { L.fromColumns = [...kx]; L.toColumns = [...kx]; }
          }
        } else {
          const arr = k === 'fc' ? L.fromColumns : L.toColumns, j = +inp.dataset.j;
          arr[j] = inp.value;
          if (k === 'fc' && !L.toColumns[j] && allColumns(byId(L.to) || {a: null, b: null}).includes(inp.value)) L.toColumns[j] = inp.value;
        }
        renderLinksStep();
      };
    });
  });
}

// ---- step 3: review & run
function renderReviewStep() {
  const el = $('#step');
  const iss = allIssues();
  const all = [...iss.feeds, ...iss.links];
  if (!S.name.trim()) all.unshift('Give the reconciliation a name');
  const pseudo = {feeds: S.feeds.map(F => ({id: feedIdOf(F), name: F.cfg.name || feedIdOf(F), keyColumns: F.cfg.keyColumns, summary: {}})),
    links: S.links.filter(l => l.from && l.to).map((l, i) => ({...l, id: 'l' + i}))};
  el.innerHTML = `<div class="grid-60">
    <section class="panel"><h2>Datasets and links</h2>
      ${lineageHtml(pseudo, {compact: true, static: true})}
      <table style="margin-top:12px"><thead><tr><th>Dataset</th><th>Baseline (A)</th><th>Test run (B)</th><th>Key</th><th>Rules</th></tr></thead><tbody>
      ${S.feeds.map(F => `<tr><td><b>${esc(F.cfg.name)}</b><div class="small muted">id ${esc(feedIdOf(F))}</div></td><td class="small">${esc(F.a ? F.a.fileName : '—')}</td><td class="small">${esc(F.b ? F.b.fileName : '—')}</td>
        <td>${esc(F.cfg.keyColumns.join(' + '))}${F.cfg.allowDuplicateKeys ? '<div class="small muted">not unique: consolidated</div>' : ''}</td>
        <td class="wrap small">${Object.keys(F.cfg.columns).length} column rules, ${F.cfg.ignoreColumns.length} ignored</td></tr>`).join('')}</tbody></table>
      ${S.links.length ? `<h3 style="margin-top:12px">Links</h3><ul class="small">${S.links.map(l => `<li>${esc((S.feeds.find(F => feedIdOf(F) === l.from) || {cfg: {}}).cfg.name || l.from)}.${esc(l.fromColumns.join('+'))}
        → ${esc((S.feeds.find(F => feedIdOf(F) === l.to) || {cfg: {}}).cfg.name || l.to)}.${esc(l.toColumns.join('+'))}${l.label ? ' <span class="muted">(' + esc(l.label) + ')</span>' : ''}</li>`).join('')}</ul>` : ''}
    </section>
    <section class="panel"><h2>Ready to run?</h2>
      ${all.length ? `<p>Fix these first:</p><ul class="issues">${all.map(x => `<li>${esc(x)}</li>`).join('')}</ul>` : '<ul class="issues"><li class="ok">Everything is set.</li></ul>'}
      <div class="row" style="margin-top:14px"><button type="button" class="btn" id="run" ${all.length ? 'disabled' : ''}>Run reconciliation</button>
        <span class="small muted">Large files run in the background; you can leave the page.</span></div>
    </section></div>${navButtons(2, 0)}`;
  requestAnimationFrame(() => drawLineageEdges(pseudo, el));
  bindNav();
  $('#run').onclick = run;
}

async function run() {
  S.tried = true;
  const iss = allIssues();
  if (!S.name.trim() || iss.feeds.length || iss.links.length) { toast('Some settings still need attention', true); renderSetup(); return; }
  const setup = {
    name: S.name.trim(),
    feeds: S.feeds.map(F => ({id: feedIdOf(F), config: feedPayload(F), baseline: F.a.uploadId, testrun: F.b.uploadId})),
    links: S.links.map(l => ({from: l.from, to: l.to, fromColumns: l.fromColumns, toColumns: l.toColumns, label: l.label || null}))
  };
  $('#run').disabled = true;
  try {
    const j = await postJson('/jobs', setup);
    location.hash = '#/job/' + j.id;
  } catch (e) { toast(e.message, true); $('#run').disabled = false; }
}

route();
