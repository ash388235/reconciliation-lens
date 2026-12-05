'use strict';
/* Reconcile UI: plain JS, no build step. Talks to /api (see ApiController). */

const $ = (s, el = document) => el.querySelector(s);
const esc = v => v == null ? '' : String(v).replace(/[&<>"']/g, c => ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
const fmtN = v => v == null || v === '' ? '' : (isFinite(+v) ? (+v).toLocaleString(undefined, {maximumFractionDigits: 6}) : v);
const app = $('#app');

async function api(path, opts = {}) {
  const res = await fetch('/api' + path, opts);
  const txt = await res.text();
  let body = null;
  try { body = txt ? JSON.parse(txt) : null; } catch { body = txt; }
  if (!res.ok) throw new Error((body && body.error) || res.statusText);
  return body;
}
const postJson = (path, obj) => api(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(obj)});

function toast(msg, err) {
  const d = document.createElement('div');
  d.textContent = msg;
  if (err) d.className = 'err';
  $('#toast').appendChild(d);
  setTimeout(() => d.remove(), err ? 8000 : 3500);
}

// ---------------------------------------------------------------- routing
window.addEventListener('hashchange', route);
$('#btn-demo').onclick = async () => {
  try { const j = await api('/demo', {method: 'POST'}); location.hash = '#/job/' + j.id; } catch (e) { toast(e.message, true); }
};
let pollTimer = null;
function route() {
  clearTimeout(pollTimer);
  const h = location.hash || '#/new';
  document.querySelectorAll('nav a').forEach(a => a.classList.toggle('on', h.startsWith(a.getAttribute('href'))));
  const m = h.match(/^#\/job\/([^/]+)(?:\/(parent|child))?(?:\/(.+))?/);
  if (m) return showJob(m[1], m[2] || 'parent', m[3] ? decodeURIComponent(m[3]) : null);
  if (h.startsWith('#/history')) return showHistory();
  if (h.startsWith('#/feeds')) return showFeeds();
  const e = h.match(/^#\/edit\/([^/]+)/);
  if (e) return showSetup(e[1]);
  return showSetup(null);
}

// ================================================================ setup form
const TYPES = ['TEXT', 'NUMERIC', 'IGNORE'];
const AGG_NUM = [['AUTO', 'Sum (default)'], ['SUM', 'Sum'], ['AVG', 'Average'], ['MIN', 'Min'], ['MAX', 'Max'], ['SET', 'Set of values'], ['FIRST', 'First row']];
const AGG_TXT = [['AUTO', 'Set of values (default)'], ['SET', 'Set of values'], ['FIRST', 'First row']];
let S = null;     // setup state
let savedFeeds = [];

function newLevel(n) {
  return {n, enabled: n === 1, cfg: {name: '', delimiter: 'auto', sheet: '', keyColumns: [], allowDuplicateKeys: false, defaultType: 'TEXT', defaultTolerance: 0,
      trim: true, caseInsensitive: false, ignoreColumns: [], columns: {}}, a: null, b: null};
}

async function showSetup(editJobId) {
  S = {name: '', levels: [newLevel(1), newLevel(2)], link: [], editOf: editJobId};
  try { savedFeeds = await api('/feeds'); } catch { savedFeeds = []; }
  if (editJobId) {
    try {
      const j = await api('/jobs/' + editJobId);
      const s = j.setup;
      S.name = s.name;
      await loadLevel(S.levels[0], s.parent, s.parentBaseline, s.parentTestrun);
      if (s.child) { S.levels[1].enabled = true; await loadLevel(S.levels[1], s.child, s.childBaseline, s.childTestrun); }
      S.link = s.linkColumns || [];
    } catch (e) { toast(e.message, true); }
  }
  renderSetup();
}

async function loadLevel(L, cfg, a, b) {
  L.cfg = normaliseCfg(JSON.parse(JSON.stringify(cfg)));
  const q = '?delimiter=' + encodeURIComponent(L.cfg.delimiter || 'auto') + '&sheet=' + encodeURIComponent(L.cfg.sheet || '');
  L.a = await api('/uploads/' + a + '/preview' + q);
  L.b = await api('/uploads/' + b + '/preview' + q);
}

function normaliseCfg(c) {
  c.columns = c.columns || {}; c.ignoreColumns = c.ignoreColumns || []; c.keyColumns = c.keyColumns || [];
  if (c.delimiter === ',' ) c.delimiter = 'comma'; else if (c.delimiter === '|') c.delimiter = 'pipe';
  else if (c.delimiter === '\t') c.delimiter = 'tab'; else if (c.delimiter === ';') c.delimiter = 'semicolon';
  return c;
}

function renderSetup() {
  app.innerHTML = `
    <h2>${S.editOf ? 'Edit rules and re-run' : 'New reconciliation'}</h2>
    ${S.editOf ? '<p class="muted">The files from the earlier run are reused. Upload new ones only if you want to replace them.</p>' : ''}
    <div class="panel"><div class="row">
      <label class="f">Reconciliation name<input type="text" id="r-name" size="50" placeholder="e.g. Basel RWA regression 2026-12-05" value="${esc(S.name)}"></label>
    </div></div>
    <div id="lvl1"></div>
    <div class="panel"><label><input type="checkbox" id="l2-on" ${S.levels[1].enabled ? 'checked' : ''}> Add a drill-down level
      <span class="muted">(e.g. trades behind each portfolio, joined on portfolio id)</span></label></div>
    <div id="lvl2" class="${S.levels[1].enabled ? '' : 'hide'}"></div>
    <div id="link" class="panel ${S.levels[1].enabled ? '' : 'hide'}"></div>
    <div class="row"><button class="btn" id="run">Run reconciliation</button><span class="muted small" id="run-msg"></span></div>`;
  $('#r-name').oninput = e => S.name = e.target.value;
  $('#l2-on').onchange = e => { S.levels[1].enabled = e.target.checked; $('#lvl2').classList.toggle('hide', !e.target.checked); $('#link').classList.toggle('hide', !e.target.checked); renderLink(); };
  renderLevel(S.levels[0]);
  renderLevel(S.levels[1]);
  renderLink();
  $('#run').onclick = run;
}

function delimOptions(v) {
  const opts = [['auto', 'Auto-detect'], ['comma', 'Comma ,'], ['pipe', 'Pipe |'], ['tab', 'Tab'], ['semicolon', 'Semicolon ;']];
  const custom = !opts.some(o => o[0] === v);
  return opts.map(o => `<option value="${o[0]}" ${o[0] === v ? 'selected' : ''}>${o[1]}</option>`).join('')
    + `<option value="__custom" ${custom ? 'selected' : ''}>Other…</option>`;
}

function renderLevel(L) {
  const el = $('#lvl' + L.n);
  const c = L.cfg;
  const title = L.n === 1 ? 'Level 1 feed <span class="muted">(e.g. portfolio-level RWA, PSE)</span>' : 'Level 2 feed <span class="muted">(drill-down, e.g. trades)</span>';
  const customDelim = !['auto', 'comma', 'pipe', 'tab', 'semicolon'].includes(c.delimiter);
  el.innerHTML = `<div class="panel">
    <h3>${title}</h3>
    <div class="row">
      <label class="f">Saved feed<select class="saved"><option value="">— new feed —</option>
        ${savedFeeds.map(f => `<option ${f.name === c.name ? 'selected' : ''}>${esc(f.name)}</option>`).join('')}</select></label>
      <label class="f">Feed name<input type="text" class="fname" value="${esc(c.name)}" placeholder="e.g. basel_portfolio"></label>
      <label class="f">Delimiter<select class="delim">${delimOptions(c.delimiter)}</select></label>
      <label class="f ${customDelim ? '' : 'hide'} cdelim-w">Custom delimiter<input type="text" class="cdelim" size="4" value="${customDelim ? esc(c.delimiter) : ''}"></label>
      <label class="f">Excel sheet<input type="text" class="sheet" size="12" value="${esc(c.sheet || '')}" placeholder="first sheet"></label>
    </div>
    <div class="row">
      ${fileBox('a', 'Baseline (A)', L.a)}
      ${fileBox('b', 'Test run (B)', L.b)}
    </div>
    <div class="row">
      <label class="f">Columns without a rule are compared as<select class="dtype">${TYPES.slice(0, 2).map(t => `<option ${t === c.defaultType ? 'selected' : ''}>${t}</option>`).join('')}</select></label>
      <label class="f">Default numeric tolerance<input type="number" step="any" class="dtol" value="${c.defaultTolerance || 0}"></label>
      <label><input type="checkbox" class="dci" ${c.caseInsensitive ? 'checked' : ''}> Text case-insensitive by default</label>
      <label><input type="checkbox" class="dtrim" ${c.trim !== false ? 'checked' : ''}> Trim spaces</label>
    </div>
    <div class="row"><label title="When many rows share the same key, they are folded into one row per key before comparing">
      <input type="checkbox" class="dups" ${c.allowDuplicateKeys ? 'checked' : ''}> <b>Key is not unique</b>: consolidate rows that share a key
      <span class="muted">(text columns become a set of distinct values, numeric columns are summed/averaged/etc., and the number of rows per key is compared)</span></label></div>
    <div class="cols"></div>
    <div class="row" style="margin-top:10px"><button class="btn ghost savefeed">Save feed definition</button>
      <span class="muted small">Saves name, delimiter, keys and column rules so the feed can be picked next time.</span></div>
  </div>`;
  const q = s => $(s, el);
  q('.saved').onchange = e => {
    const f = savedFeeds.find(x => x.name === e.target.value);
    if (f) { L.cfg = normaliseCfg(JSON.parse(JSON.stringify(f))); renderLevel(L); renderLink(); refreshPreviews(L); }
  };
  q('.fname').oninput = e => c.name = e.target.value;
  q('.delim').onchange = e => {
    const v = e.target.value;
    q('.cdelim-w').classList.toggle('hide', v !== '__custom');
    if (v !== '__custom') { c.delimiter = v; refreshPreviews(L); }
  };
  q('.cdelim').onchange = e => { c.delimiter = e.target.value || 'auto'; refreshPreviews(L); };
  q('.sheet').onchange = e => { c.sheet = e.target.value; refreshPreviews(L); };
  q('.dtype').onchange = e => { c.defaultType = e.target.value; renderCols(L); };
  q('.dtol').onchange = e => c.defaultTolerance = +e.target.value || 0;
  q('.dci').onchange = e => c.caseInsensitive = e.target.checked;
  q('.dtrim').onchange = e => c.trim = e.target.checked;
  q('.dups').onchange = e => { c.allowDuplicateKeys = e.target.checked; renderCols(L); };
  for (const side of ['a', 'b']) q('.up-' + side).onchange = e => upload(L, side, e.target.files[0]);
  q('.savefeed').onclick = async () => {
    try {
      if (!c.name) throw new Error('Give the feed a name first');
      await postJson('/feeds', feedPayload(L));
      savedFeeds = await api('/feeds');
      toast('Saved feed "' + c.name + '"');
    } catch (e) { toast(e.message, true); }
  };
  renderCols(L);
}

function fileBox(side, label, p) {
  return `<div class="file"><div class="muted small">${label}</div>
    ${p ? `<div class="name">${esc(p.fileName)}</div><div class="muted small">${(p.bytes / 1024).toFixed(1)} KB · ${p.headers.length} columns
      ${p.excel ? ' · Excel' : ' · delimiter ' + esc(p.delimiter === '\t' ? 'TAB' : p.delimiter)}</div>` : '<div class="muted">No file yet</div>'}
    <input type="file" class="up-${side}" accept=".csv,.txt,.dat,.psv,.tsv,.xlsx,.xls,.xlsm"></div>`;
}

async function upload(L, side, file) {
  if (!file) return;
  const fd = new FormData();
  fd.append('file', file);
  fd.append('delimiter', L.cfg.delimiter);
  if (L.cfg.sheet) fd.append('sheet', L.cfg.sheet);
  toast('Uploading ' + file.name + '…');
  try {
    L[side] = await api('/uploads', {method: 'POST', body: fd});
    if (!L.cfg.name) L.cfg.name = file.name.replace(/\.[^.]+$/, '').replace(/_(baseline|testrun|test|base|a|b)$/i, '');
    guessRules(L);
    renderLevel(L);
    renderLink();
  } catch (e) { toast(e.message, true); }
}

async function refreshPreviews(L) {
  for (const side of ['a', 'b']) {
    if (!L[side]) continue;
    try {
      L[side] = await api('/uploads/' + L[side].uploadId + '/preview?delimiter=' + encodeURIComponent(L.cfg.delimiter) + '&sheet=' + encodeURIComponent(L.cfg.sheet || ''));
    } catch (e) { toast(e.message, true); }
  }
  renderLevel(L);
  renderLink();
}

function allColumns(L) {
  const cols = [];
  for (const p of [L.a, L.b]) if (p) for (const h of p.headers) if (!cols.includes(h)) cols.push(h);
  return cols;
}

function guessRules(L) {
  const c = L.cfg;
  const p = L.a || L.b;
  if (!p) return;
  for (const h of p.headers) {
    if (c.columns[h] || c.ignoreColumns.includes(h) || c.keyColumns.includes(h)) continue;
    if (p.looksNumeric[h] && !/(_id|id|_code|code|date|_dt)$/i.test(h)) c.columns[h] = {type: 'NUMERIC', tolerance: c.defaultTolerance || 0};
  }
  if (!c.keyColumns.length) {
    const k = p.headers.find(h => /^(id|.*_id|.*key|trade_?id|deal_?id)$/i.test(h));
    if (k) c.keyColumns = [k];
  }
}

function ruleOf(c, col) {
  if (c.ignoreColumns.includes(col)) return {type: 'IGNORE'};
  return c.columns[col] || {type: c.defaultType, tolerance: c.defaultTolerance, caseInsensitive: c.caseInsensitive, _default: true};
}

function renderCols(L) {
  const el = $('#lvl' + L.n + ' .cols');
  const cols = allColumns(L);
  const c = L.cfg;
  if (!cols.length) { el.innerHTML = '<p class="muted">Upload the files to set the key and column rules.</p>'; return; }
  const sample = (p, h) => { if (!p) return ''; const i = p.headers.indexOf(h); return i < 0 ? '<span class="muted">missing</span>' : esc(p.rows[0] ? p.rows[0][i] : ''); };
  el.innerHTML = `<div class="tablewrap" style="max-height:420px"><table class="coltable"><thead><tr>
    <th>Column</th><th>Sample A</th><th>Sample B</th><th>Key</th><th>Compare as</th><th>Tolerance (abs)</th><th>Tolerance %</th><th>Round to dp</th>
    <th>Ignore decimals</th><th>Case-insensitive</th>${c.allowDuplicateKeys ? '<th>Consolidate rows by</th>' : ''}</tr></thead><tbody>
    ${cols.map(h => {
      const r = ruleOf(c, h), key = c.keyColumns.includes(h), num = r.type === 'NUMERIC', txt = r.type === 'TEXT';
      return `<tr data-c="${esc(h)}" class="${key ? 'key' : ''} ${r.type === 'IGNORE' ? 'ign' : ''}">
        <td><b>${esc(h)}</b></td><td>${sample(L.a, h)}</td><td>${sample(L.b, h)}</td>
        <td><input type="checkbox" data-k="key" ${key ? 'checked' : ''}></td>
        <td>${key ? '<span class="muted">join key</span>' : `<select data-k="type">${TYPES.map(t => `<option ${t === r.type ? 'selected' : ''}>${t}</option>`).join('')}</select>`}</td>
        <td>${num && !key ? `<input type="number" step="any" min="0" data-k="tolerance" value="${r.tolerance || 0}">` : ''}</td>
        <td>${num && !key ? `<input type="number" step="any" min="0" data-k="tolerancePct" value="${r.tolerancePct ?? ''}" placeholder="off">` : ''}</td>
        <td>${num && !key ? `<input type="number" step="1" min="0" data-k="round" value="${r.round ?? ''}" placeholder="off">` : ''}</td>
        <td>${num && !key ? `<input type="checkbox" data-k="ignoreDecimals" ${r.ignoreDecimals ? 'checked' : ''}>` : ''}</td>
        <td>${txt && !key ? `<input type="checkbox" data-k="caseInsensitive" ${r.caseInsensitive ? 'checked' : ''}>` : ''}</td>
        ${c.allowDuplicateKeys ? `<td>${key || r.type === 'IGNORE' ? '' : `<select data-k="aggregate">${(num ? AGG_NUM : AGG_TXT).map(([v, l]) => `<option value="${v}" ${(r.aggregate || 'AUTO') === v ? 'selected' : ''}>${l}</option>`).join('')}</select>`}</td>` : ''}</tr>`;
    }).join('')}</tbody></table></div>
    <p class="muted small">Key columns join A and B (tick more than one for a composite key).${c.allowDuplicateKeys ? ' Rows sharing a key are consolidated first: a single distinct value stays as it is, several become a set {x; y} and the sets are compared; numbers use the chosen aggregate; a row_count column is added.' : ''} Tolerance 0 = exact match. A numeric value matches if it is within the absolute tolerance <i>or</i> the % tolerance. Ignore decimals compares only the whole-number part.</p>`;
  el.querySelectorAll('tr[data-c]').forEach(tr => {
    const h = tr.dataset.c;
    tr.querySelectorAll('[data-k]').forEach(inp => inp.onchange = () => {
      const k = inp.dataset.k;
      if (k === 'key') {
        c.keyColumns = inp.checked ? [...c.keyColumns, h] : c.keyColumns.filter(x => x !== h);
        renderCols(L); renderLink(); return;
      }
      if (k === 'type') {
        c.ignoreColumns = c.ignoreColumns.filter(x => x !== h);
        if (inp.value === 'IGNORE') { c.ignoreColumns.push(h); delete c.columns[h]; }
        else c.columns[h] = {...(c.columns[h] || {tolerance: c.defaultTolerance}), type: inp.value};
        renderCols(L); return;
      }
      const r = c.columns[h] = {...ruleOf(c, h)};
      delete r._default;
      if (k === 'aggregate') r[k] = inp.value;
      else if (inp.type === 'checkbox') r[k] = inp.checked;
      else r[k] = inp.value === '' ? null : +inp.value;
      if (k === 'tolerance' && r[k] == null) r[k] = 0;
    });
  });
}

function renderLink() {
  const el = $('#link');
  const p = S.levels[0], ch = S.levels[1];
  if (!ch.enabled) return;
  const keys = p.cfg.keyColumns, ccols = allColumns(ch);
  if (!keys.length || !ccols.length) { el.innerHTML = '<h3>Link Level 2 to Level 1</h3><p class="muted">Pick the Level 1 key and upload the Level 2 files first.</p>'; return; }
  S.link = keys.map((k, i) => S.link[i] && ccols.includes(S.link[i]) ? S.link[i] : (ccols.includes(k) ? k : ''));
  el.innerHTML = `<h3>Link Level 2 to Level 1</h3><div class="row">${keys.map((k, i) => `<label class="f">Level 1 key <b>${esc(k)}</b> = Level 2 column
      <select data-i="${i}"><option value="">— pick —</option>${ccols.map(cc => `<option ${cc === S.link[i] ? 'selected' : ''}>${esc(cc)}</option>`).join('')}</select></label>`).join('')}</div>
      <p class="muted small">Each Level 1 row (e.g. a portfolio) drills down to the Level 2 rows (e.g. trades) whose link column has the same value.</p>`;
  el.querySelectorAll('select').forEach(s => s.onchange = () => S.link[+s.dataset.i] = s.value);
}

function feedPayload(L) {
  const c = JSON.parse(JSON.stringify(L.cfg));
  for (const k of Object.keys(c.columns)) { delete c.columns[k]._default; if (c.keyColumns.includes(k)) delete c.columns[k]; }
  c.ignoreColumns = c.ignoreColumns.filter(x => !c.keyColumns.includes(x));
  return c;
}

async function run() {
  const [p, ch] = S.levels;
  try {
    if (!p.a || !p.b) throw new Error('Upload both Level 1 files (baseline and test run)');
    if (!p.cfg.keyColumns.length) throw new Error('Tick at least one Level 1 key column');
    if (!p.cfg.name) throw new Error('Give the Level 1 feed a name');
    const setup = {name: S.name, parent: feedPayload(p), parentBaseline: p.a.uploadId, parentTestrun: p.b.uploadId};
    if (ch.enabled) {
      if (!ch.a || !ch.b) throw new Error('Upload both Level 2 files, or untick the drill-down level');
      if (!ch.cfg.keyColumns.length) throw new Error('Tick at least one Level 2 key column');
      if (!ch.cfg.name) throw new Error('Give the Level 2 feed a name');
      if (S.link.some(x => !x)) throw new Error('Pick the Level 2 link column for each Level 1 key');
      Object.assign(setup, {child: feedPayload(ch), childBaseline: ch.a.uploadId, childTestrun: ch.b.uploadId, linkColumns: S.link});
    }
    $('#run').disabled = true;
    const j = await postJson('/jobs', setup);
    location.hash = '#/job/' + j.id;
  } catch (e) { toast(e.message, true); $('#run').disabled = false; }
}

// ================================================================ history & feeds
async function showHistory() {
  const jobs = await api('/jobs');
  app.innerHTML = `<h2>History</h2><div class="panel">${jobs.length ? `<table><thead><tr><th>Name</th><th>Run</th><th>Level 1</th><th>Level 2</th><th>Started</th><th></th></tr></thead><tbody>
    ${jobs.map(j => `<tr class="clickable" data-id="${j.id}"><td>${esc(j.name)}</td><td><span class="badge ${j.status}">${j.status}</span></td>
      <td>${j.parentStatus ? `<span class="badge ${j.parentStatus}">${j.parentStatus}</span>` : ''}</td>
      <td>${j.childStatus ? `<span class="badge ${j.childStatus}">${j.childStatus}</span>` : ''}</td>
      <td>${new Date(j.created).toLocaleString()}</td><td class="muted small">${esc(j.id)}</td></tr>`).join('')}</tbody></table>`
    : '<p class="muted">No reconciliations yet. Results are kept in memory until the app restarts.</p>'}</div>`;
  app.querySelectorAll('tr[data-id]').forEach(tr => tr.onclick = () => location.hash = '#/job/' + tr.dataset.id);
}

async function showFeeds() {
  const feeds = await api('/feeds');
  const rules = f => Object.entries(f.columns || {}).map(([k, r]) => `<span class="chip">${esc(k)}: ${esc(r.type.toLowerCase())}${r.type === 'NUMERIC' ? (r.ignoreDecimals ? ' ignore dp' : ' ±' + r.tolerance + (r.tolerancePct != null ? ' / ' + r.tolerancePct + '%' : '') + (r.round != null ? ' rnd ' + r.round : '')) : (r.caseInsensitive ? ' ci' : '')}</span>`).join('');
  app.innerHTML = `<h2>Saved feeds</h2><div class="panel">${feeds.length ? `<table><thead><tr><th>Name</th><th>Delimiter</th><th>Key</th><th>Ignored</th><th>Column rules</th><th></th></tr></thead><tbody>
    ${feeds.map(f => `<tr><td><b>${esc(f.name)}</b></td><td>${esc(f.delimiter === '\t' ? 'TAB' : f.delimiter)}</td><td>${esc((f.keyColumns || []).join(', '))}</td>
      <td>${esc((f.ignoreColumns || []).join(', '))}</td><td style="white-space:normal">${rules(f)}</td>
      <td><button class="btn small ghost" data-del="${esc(f.name)}">Delete</button></td></tr>`).join('')}</tbody></table>` : '<p class="muted">No saved feeds yet.</p>'}</div>`;
  app.querySelectorAll('[data-del]').forEach(b => b.onclick = async () => {
    await api('/feeds/' + encodeURIComponent(b.dataset.del), {method: 'DELETE'});
    showFeeds();
  });
}

// ================================================================ results
let V = null;   // results view state

async function showJob(id, level = 'parent', group = null) {
  let j;
  try { j = await api('/jobs/' + id); } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)}</div>`; return; }
  if (j.status === 'QUEUED' || j.status === 'RUNNING' || j.status === 'FAILED') {
    app.innerHTML = `<h2>${esc(j.name)} <span class="badge ${j.status}">${j.status}</span></h2>
      <div class="panel">${j.error ? `<p style="color:var(--bad)"><b>Error:</b> ${esc(j.error)}</p><p><a href="#/edit/${j.id}">Fix the setup and re-run</a></p>` : `<p>${esc(j.message)}</p>`}
      <div class="log">${esc((j.log || []).join('\n'))}</div></div>`;
    if (j.status !== 'FAILED') pollTimer = setTimeout(() => showJob(id, level, group), 1000);
    return;
  }
  if (level === 'child' && !j.hasChild) level = 'parent';
  V = {job: j, level, group: level === 'child' ? group : null, tab: 'compare', filter: 'diffs', column: '', search: '', page: 0, size: 50, onlyDiffCols: true};
  renderResults();
}

function lvlName(level) {
  const s = V.job.setup;
  return level === 'child' ? (s.child.name || 'Level 2') : (s.parent.name || 'Level 1');
}

async function renderResults() {
  const j = V.job;
  const q = new URLSearchParams({level: V.level});
  if (V.group) q.set('group', V.group);
  let sum;
  try { sum = await api('/jobs/' + j.id + '/summary?' + q); } catch (e) { toast(e.message, true); return; }
  V.sum = sum;
  const hasChild = j.hasChild;
  const groupLabel = V.group ? V.group.split('\u001f').join(' | ') : '';
  app.innerHTML = `
    <div class="row" style="justify-content:space-between">
      <h2 style="margin:0">${esc(j.name)} <span class="badge ${sum.status}">${sum.status}</span></h2>
      <div class="row" style="margin:0">
        <a class="btn ghost" style="color:var(--accent);border-color:var(--accent);text-decoration:none" href="/api/jobs/${j.id}/export?${q}">Export this view to Excel</a>
        <a class="btn ghost" style="color:var(--accent);border-color:var(--accent);text-decoration:none" href="#/edit/${j.id}">Edit rules and re-run</a>
      </div>
    </div>
    <p class="muted small">Baseline <b>${esc(sum.baselineFile)}</b> vs test run <b>${esc(sum.testrunFile)}</b> · key ${esc(sum.keyColumns.join(' + '))}
      ${sum.elapsedMs != null ? ` · ${sum.elapsedMs} ms, ${sum.partitions} partition(s), ${sum.threads} thread(s)` : ''}</p>
    ${hasChild ? `<div class="levels">
      <a data-l="parent" class="${V.level === 'parent' ? 'on' : ''}">Level 1: ${esc(lvlName('parent'))} <span class="badge ${j.parent.status}">${j.parent.status}</span></a>
      <a data-l="child" class="${V.level === 'child' && !V.group ? 'on' : ''}">Level 2: all ${esc(lvlName('child'))} <span class="badge ${j.child.status}">${j.child.status}</span></a>
      ${V.group ? `<a class="on">Level 2: ${esc(lvlName('child'))} for ${esc(j.setup.parent.keyColumns.join('+'))} = ${esc(groupLabel)}</a>` : ''}
    </div>` : ''}
    ${V.group ? `<div class="crumbs"><a data-back>← back to Level 1</a></div>` : ''}
    <div class="cards">
      ${card('Rows baseline (A)', sum.rowsA)}${card('Rows test run (B)', sum.rowsB)}
      ${card('Row count diff', (sum.rowCountDiff > 0 ? '+' : '') + fmtN(sum.rowCountDiff), sum.rowCountDiff ? 'bad' : 'good')}
      ${card('Matching keys', sum.matchedKeys)}
      ${card('Keys fully equal', sum.matchedEqual, '', 'equal')}
      ${card('Keys with value diffs', sum.matchedWithDiffs, sum.matchedWithDiffs ? 'bad' : 'good', 'diffs')}
      ${card('Only in baseline', sum.onlyInA, sum.onlyInA ? 'bad' : 'good', 'onlyA')}
      ${card('Only in test run', sum.onlyInB, sum.onlyInB ? 'bad' : 'good', 'onlyB')}
      ${!V.group ? card(sum.allowDuplicateKeys ? 'Extra rows folded into keys A / B' : 'Duplicate keys A / B', fmtN(sum.duplicateKeysA) + ' / ' + fmtN(sum.duplicateKeysB), sum.duplicateKeysA + sum.duplicateKeysB && !sum.allowDuplicateKeys ? 'bad' : 'good', 'dups') : ''}
      ${card('Cell differences', sum.cellDiffs, sum.cellDiffs ? 'bad' : 'good')}
    </div>
    ${schemaNote(sum)}
    <div class="panel"><h3>Columns</h3><div class="tablewrap" style="max-height:330px"><table><thead><tr><th>Column</th><th>Rule</th>
      <th class="num">Mismatches</th><th class="num">Match %</th><th class="num">Total A</th><th class="num">Total B</th><th class="num">Total diff</th><th class="num">Diff %</th></tr></thead><tbody>
      ${sum.columns.map(c => `<tr class="clickable" data-col="${esc(c.column)}"><td><b>${esc(c.column)}</b></td><td class="muted">${esc(c.rule)}</td>
        <td class="num ${c.mismatches ? 'bad' : ''}">${fmtN(c.mismatches)}</td><td class="num">${c.matchPct}</td>
        <td class="num">${fmtN(c.totalA)}</td><td class="num">${fmtN(c.totalB)}</td>
        <td class="num ${c.totalDiff && +c.totalDiff !== 0 ? 'bad' : ''}">${fmtN(c.totalDiff)}</td><td class="num">${c.totalDiffPct ?? ''}</td></tr>`).join('')}
    </tbody></table></div><p class="muted small">Click a column to list only the rows where it differs. Totals are over all rows of each file${V.group ? ' in this group' : ''}.</p></div>
    <div class="panel">
      <div class="tabs">
        ${tab('compare', 'Compare matched keys')}${tab('onlyA', 'Only in baseline (' + fmtN(sum.onlyInA) + ')')}${tab('onlyB', 'Only in test run (' + fmtN(sum.onlyInB) + ')')}
        ${!V.group ? tab('dups', sum.allowDuplicateKeys ? 'Keys with multiple rows' : 'Duplicate keys') : ''}
        ${V.level === 'child' && !V.group && j.setup.linkColumns?.length ? tab('groups', 'By ' + j.setup.linkColumns.join('+')) : ''}
      </div>
      <div class="row" id="filters"></div>
      <div id="grid"></div>
    </div>`;
  app.querySelectorAll('.levels a[data-l]').forEach(a => a.onclick = () => location.hash = '#/job/' + j.id + '/' + a.dataset.l);
  const back = $('[data-back]');
  if (back) back.onclick = () => location.hash = '#/job/' + j.id;
  app.querySelectorAll('.tabs a').forEach(a => a.onclick = () => { V.tab = a.dataset.t; V.page = 0; renderResults(); });
  app.querySelectorAll('tr[data-col]').forEach(tr => tr.onclick = () => { Object.assign(V, {tab: 'compare', filter: 'diffs', column: tr.dataset.col, page: 0}); renderResults(); });
  app.querySelectorAll('.card[data-go]').forEach(c => c.onclick = () => {
    const g = c.dataset.go;
    if (g === 'diffs' || g === 'equal') Object.assign(V, {tab: 'compare', filter: g, column: ''}); else V.tab = g;
    V.page = 0; renderResults();
  });
  renderFilters();
  loadGrid();
}

function card(label, v, cls = '', go = '') {
  return `<div class="card ${cls} ${go ? 'click' : ''}" ${go ? `data-go="${go}"` : ''}><div class="v">${typeof v === 'number' ? fmtN(v) : esc(v)}</div><div class="l">${esc(label)}</div></div>`;
}
function tab(t, label) { return `<a data-t="${t}" class="${V.tab === t ? 'on' : ''}">${esc(label)}</a>`; }

function schemaNote(s) {
  const parts = [];
  if (s.columnsOnlyInA?.length) parts.push('Columns only in baseline: ' + s.columnsOnlyInA.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.columnsOnlyInB?.length) parts.push('Columns only in test run: ' + s.columnsOnlyInB.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.columnsIgnored?.length) parts.push('Ignored: ' + s.columnsIgnored.map(c => `<span class="chip">${esc(c)}</span>`).join(''));
  if (s.truncated) parts.push('<b>Detail rows were capped</b> (counts are exact). Raise recon.engine.max-detail-rows to keep more.');
  return parts.length ? `<div class="panel small">${parts.join('<br>')}</div>` : '';
}

function renderFilters() {
  const el = $('#filters');
  const cols = V.sum.columns;
  if (V.tab === 'compare') {
    el.innerHTML = `
      <label class="f">Show<select id="f-filter">
        <option value="diffs" ${V.filter === 'diffs' ? 'selected' : ''}>Keys with differences</option>
        <option value="all" ${V.filter === 'all' ? 'selected' : ''}>All matched keys</option>
        <option value="equal" ${V.filter === 'equal' ? 'selected' : ''}>Fully equal keys</option></select></label>
      <label class="f">Column differs<select id="f-col"><option value="">any column</option>
        ${cols.filter(c => c.mismatches > 0).map(c => `<option ${c.column === V.column ? 'selected' : ''}>${esc(c.column)}</option>`).join('')}</select></label>
      <label class="f">Search key or value<input type="text" id="f-search" value="${esc(V.search)}" placeholder="e.g. TRD000123"></label>
      <label><input type="checkbox" id="f-cols" ${V.onlyDiffCols ? 'checked' : ''}> Only columns that have differences</label>
      <label class="f">Rows/page<select id="f-size">${[25, 50, 100, 250, 500].map(n => `<option ${n === V.size ? 'selected' : ''}>${n}</option>`).join('')}</select></label>`;
    $('#f-filter').onchange = e => { V.filter = e.target.value; V.page = 0; loadGrid(); };
    $('#f-col').onchange = e => { V.column = e.target.value; V.page = 0; loadGrid(); };
    $('#f-cols').onchange = e => { V.onlyDiffCols = e.target.checked; loadGrid(); };
  } else if (V.tab !== 'dups') {
    el.innerHTML = `<label class="f">Search<input type="text" id="f-search" value="${esc(V.search)}"></label>
      ${V.tab === 'groups' ? `<label class="f">Show<select id="f-filter"><option value="diffs" ${V.filter !== 'all' ? 'selected' : ''}>Groups with issues</option><option value="all" ${V.filter === 'all' ? 'selected' : ''}>All groups</option></select></label>` : ''}
      <label class="f">Rows/page<select id="f-size">${[25, 50, 100, 250, 500].map(n => `<option ${n === V.size ? 'selected' : ''}>${n}</option>`).join('')}</select></label>`;
    if ($('#f-filter')) $('#f-filter').onchange = e => { V.filter = e.target.value; V.page = 0; loadGrid(); };
  } else el.innerHTML = '';
  const s = $('#f-search');
  if (s) { let t; s.oninput = () => { clearTimeout(t); t = setTimeout(() => { V.search = s.value; V.page = 0; loadGrid(); }, 300); }; }
  const z = $('#f-size');
  if (z) z.onchange = e => { V.size = +e.target.value; V.page = 0; loadGrid(); };
}

async function loadGrid() {
  const q = new URLSearchParams({level: V.level, tab: V.tab, filter: V.filter, page: V.page, size: V.size});
  if (V.group) q.set('group', V.group);
  if (V.column) q.set('column', V.column);
  if (V.search) q.set('search', V.search);
  let d;
  try { d = await api('/jobs/' + V.job.id + '/rows?' + q); } catch (e) { toast(e.message, true); return; }
  const g = $('#grid');
  if (V.tab === 'compare') g.innerHTML = compareTable(d);
  else if (V.tab === 'onlyA' || V.tab === 'onlyB') g.innerHTML = sideTable(d);
  else if (V.tab === 'groups') g.innerHTML = groupsTable(d);
  else g.innerHTML = dupsTable(d);
  if (V.tab !== 'dups') g.insertAdjacentHTML('beforeend', pager(d));
  g.querySelectorAll('[data-drill]').forEach(a => a.onclick = ev => {
    ev.stopPropagation();
    location.hash = '#/job/' + V.job.id + '/child/' + encodeURIComponent(a.dataset.drill);
  });
  g.querySelectorAll('[data-page]').forEach(b => b.onclick = () => { V.page = +b.dataset.page; loadGrid(); });
}

function drillCell(d) {
  if (!d) return '';
  const lbl = `${fmtN(d.rowsA)} / ${fmtN(d.rowsB)}`;
  return `<td><span class="drill" data-drill="${esc(d.groupKey)}" title="Open the Level 2 rows for this key">${esc(lvlName('child'))} ${lbl}${d.issues ? ` · <span style="color:var(--bad)">${fmtN(d.issues)} with issues</span>` : ' · all match'} ▸</span></td>`;
}

function compareTable(d) {
  if (!d.rows.length) return '<p class="muted">No rows.</p>';
  let idx = d.columns.map((c, i) => i);
  if (V.onlyDiffCols && V.filter !== 'equal') {
    const shown = idx.filter(i => d.rows.some(r => r.cells[i].m));
    if (shown.length) idx = shown;
  }
  const drill = V.level === 'parent' && V.job.hasChild;
  const grp = V.level === 'child';
  return `<div class="tablewrap"><table><thead><tr>${d.keyColumns.map(k => `<th>${esc(k)}</th>`).join('')}
      ${grp ? `<th>${esc((V.job.setup.linkColumns || []).join('+'))}</th>` : ''}<th>Status</th>${drill ? '<th>Drill-down</th>' : ''}
      ${idx.map(i => `<th class="${d.columns[i].numeric ? 'num' : ''}" title="${esc(d.columns[i].rule)}">${esc(d.columns[i].name)}</th>`).join('')}</tr></thead><tbody>
    ${d.rows.map(r => `<tr>${r.key.map(k => `<td><b>${esc(k)}</b></td>`).join('')}
      ${grp ? `<td>${esc(r.group)}${r.groupB ? ` → <b style="color:var(--bad)">${esc(r.groupB)}</b>` : ''}</td>` : ''}
      <td><span class="badge ${r.status}">${r.status}</span></td>${drill ? drillCell(r.drill) : ''}
      ${idx.map(i => cellHtml(r.cells[i], d.columns[i].numeric)).join('')}</tr>`).join('')}
    </tbody></table></div>${d.truncated ? '<p class="muted small">Detail rows were capped; counts above are exact.</p>' : ''}`;
}

function cellHtml(c, numeric) {
  const cls = numeric ? 'num' : '';
  if (!c.m) {
    const same = c.a === c.b;
    return `<td class="${cls}">${esc(c.a)}${same ? '' : `<span class="muted small" title="within tolerance"> ≈ ${esc(c.b)}</span>`}</td>`;
  }
  const sa = toSet(c.a), sb = toSet(c.b);
  if (sa.length > 1 || sb.length > 1) {
    const minus = sa.filter(x => !sb.includes(x)), plus = sb.filter(x => !sa.includes(x));
    return `<td class="bad" title="value sets, baseline → test run" style="white-space:normal;min-width:180px">${esc(c.a)} → <span class="b">${esc(c.b)}</span>
      <span class="delta">${minus.length ? 'missing in B: ' + esc(minus.join('; ')) : ''}${minus.length && plus.length ? ' · ' : ''}${plus.length ? 'new in B: ' + esc(plus.join('; ')) : ''}</span></td>`;
  }
  return `<td class="${cls} bad" title="baseline → test run"><span>${esc(c.a) || '<i class="muted">blank</i>'}</span> → <span class="b">${esc(c.b) || '<i>blank</i>'}</span>
    ${c.d != null ? `<span class="delta">Δ ${fmtN(c.d)}${c.p != null ? ` (${c.p}%)` : ''}</span>` : ''}</td>`;
}

function toSet(v) {
  if (v == null) return [];
  return v.startsWith('{') && v.endsWith('}') ? v.slice(1, -1).split('; ') : [v];
}

function sideTable(d) {
  if (!d.rows.length) return '<p class="muted">No rows.</p>';
  const drill = V.level === 'parent' && V.job.hasChild;
  return `<div class="tablewrap"><table><thead><tr>${drill ? '<th>Drill-down</th>' : ''}${d.headers.map(h => `<th>${esc(h)}</th>`).join('')}</tr></thead><tbody>
    ${d.rows.map(r => `<tr>${drill ? drillCell(r.drill) : ''}${r.row.map(v => `<td>${esc(v)}</td>`).join('')}</tr>`).join('')}</tbody></table></div>`;
}

function groupsTable(d) {
  if (!d.rows.length) return '<p class="muted">No groups with issues.</p>';
  return `<div class="tablewrap"><table><thead><tr><th>${esc(d.groupColumns.join(' + '))}</th><th class="num">Rows A</th><th class="num">Rows B</th>
    <th class="num">Matched</th><th class="num">With diffs</th><th class="num">Only A</th><th class="num">Only B</th><th></th></tr></thead><tbody>
    ${d.rows.map(r => `<tr class="clickable"><td><b>${esc(r.group)}</b></td><td class="num">${fmtN(r.rowsA)}</td><td class="num">${fmtN(r.rowsB)}</td>
      <td class="num">${fmtN(r.matched)}</td><td class="num ${r.withDiffs ? 'bad' : ''}">${fmtN(r.withDiffs)}</td>
      <td class="num ${r.onlyA ? 'bad' : ''}">${fmtN(r.onlyA)}</td><td class="num ${r.onlyB ? 'bad' : ''}">${fmtN(r.onlyB)}</td>
      <td><span class="drill" data-drill="${esc(r.groupKey)}">Open ▸</span></td></tr>`).join('')}</tbody></table></div>`;
}

function dupsTable(d) {
  if (!d.rows.length) return '<p class="muted">No duplicate keys.</p>';
  return `<div class="tablewrap"><table><thead><tr><th>Side</th><th>Key</th><th class="num">Occurrences</th></tr></thead><tbody>
    ${d.rows.map(r => `<tr><td>${esc(r.side)}</td><td>${esc(r.key)}</td><td class="num">${r.count}</td></tr>`).join('')}</tbody></table></div>
    <p class="muted small">${V.sum.allowDuplicateKeys ? 'These keys have several rows; they were consolidated into one row per key before comparing.' : 'Only the first row of a duplicated key is compared. Tick "Key is not unique" on the feed to consolidate them instead.'}</p>`;
}

function pager(d) {
  const pages = Math.max(1, Math.ceil(d.total / d.size));
  if (pages <= 1) return `<div class="pager muted small">${fmtN(d.total)} row(s)</div>`;
  return `<div class="pager"><button class="btn small ghost" data-page="0" ${d.page === 0 ? 'disabled' : ''}>« First</button>
    <button class="btn small ghost" data-page="${d.page - 1}" ${d.page === 0 ? 'disabled' : ''}>‹ Prev</button>
    <span class="small">Page ${d.page + 1} of ${pages} · ${fmtN(d.total)} rows</span>
    <button class="btn small ghost" data-page="${d.page + 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Next ›</button>
    <button class="btn small ghost" data-page="${pages - 1}" ${d.page + 1 >= pages ? 'disabled' : ''}>Last »</button></div>`;
}

route();
