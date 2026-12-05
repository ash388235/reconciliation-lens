'use strict';
/*
 * Setup wizard: datasets (files, key, column rules incl. advanced engine options), links, review and run.
 * Uses helpers from app.js.
 */
// ================================================================ setup wizard
const TYPES = ['TEXT', 'NUMERIC', 'DATE', 'DATETIME', 'BOOLEAN', 'IGNORE'];
const TYPE_TXT = {TEXT: 'Text', NUMERIC: 'Number', DATE: 'Date', DATETIME: 'Date + time', BOOLEAN: 'Yes / no', IGNORE: 'Ignore'};
const AGG_NUM = [['AUTO', 'Sum (default)'], ['SUM', 'Sum'], ['AVG', 'Average'], ['MIN', 'Min'], ['MAX', 'Max'], ['SET', 'Set of values'], ['FIRST', 'First row']];
const AGG_TXT = [['AUTO', 'Set of values (default)'], ['SET', 'Set of values'], ['FIRST', 'First row']];
let S = null;          // wizard state
let savedFeeds = [];
let uidSeq = 0;

function newFeed() {
  return {uid: ++uidSeq, id: '', onDemand: false, cfg: {name: '', delimiter: 'auto', sheet: '', encoding: 'auto', keyColumns: [], allowDuplicateKeys: false, defaultType: 'TEXT', defaultTolerance: 0,
    trim: true, caseInsensitive: false, ignoreColumns: [], columns: {}}, a: null, b: null, aRef: null, bRef: null};
}
const feedIdOf = F => (F.id || F.cfg.name || 'feed' + F.uid).trim().replace(/[^A-Za-z0-9_-]/g, '_');

async function showSetup(editJobId) {
  S = {name: '', step: 1, feeds: [newFeed()], links: [], sel: 0, editOf: editJobId, tried: false};
  if (!can('ANALYST')) {
    app.innerHTML = `<div class="panel"><h1>New reconciliation</h1><p>Setting up and running reconciliations needs the ANALYST role. You are signed in as <b>${esc(ME.user)}</b> (${esc((ME.roles || []).join(', ') || 'no role')}).</p></div>`;
    return;
  }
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
        F.onDemand = !!f.onDemand;
        F.derivedColumns = f.derivedColumns ? [...f.derivedColumns] : null;
        F.cfg = normaliseCfg(JSON.parse(JSON.stringify(f.config)));
        [F.a, F.b] = await Promise.all([previewOf(f.baseline, F.cfg), previewOf(f.testrun, F.cfg)]);
        F.aRef = isUploadId(f.baseline) && F.a ? null : f.baseline; F.bRef = isUploadId(f.testrun) && F.b ? null : f.testrun;
        S.feeds.push(F);
      }
      if (!S.feeds.length) S.feeds = [newFeed()];
      S.links = (s.links || []).map(l => ({from: l.from, to: l.to, fromColumns: [...l.fromColumns], toColumns: [...l.toColumns], label: l.label || '',
        dependentColumns: l.dependentColumns ? [...l.dependentColumns] : null}));
    } catch (e) { toast('Could not load the earlier setup: ' + e.message, true); }
  }
  renderSetup();
}

/** Preview of a source reference: an upload id, else a server path / S3 URI (null if neither can be read). */
async function previewOf(ref, cfg) {
  const q = {delimiter: cfg.delimiter || 'auto', sheet: cfg.sheet || ''};
  if (isUploadId(ref)) { try { return await api('/uploads/' + ref + '/preview' + qs(q)); } catch { /* gone */ } }
  try { return await postJson('/uploads/server-file', {path: ref, ...q}); } catch { return null; }
}

/** Removes null / empty fields so a rule only lists what was set (the server applies feed defaults to the rest). */
function compact(o) {
  if (!o || typeof o !== 'object' || Array.isArray(o)) return o;
  for (const k of Object.keys(o)) {
    const v = o[k];
    if (v == null || v === '' || (Array.isArray(v) && !v.length) || (typeof v === 'object' && !Array.isArray(v) && !Object.keys(v).length)) delete o[k];
  }
  return o;
}
function normaliseCfg(c) {
  c.columns = c.columns || {}; c.ignoreColumns = c.ignoreColumns || []; c.keyColumns = c.keyColumns || [];
  for (const k of Object.keys(c.columns)) {
    const r = compact(c.columns[k]);
    if (r.aggregate === 'AUTO') delete r.aggregate;
    if (r.trim === true) delete r.trim;
    if (r.caseInsensitive === false) delete r.caseInsensitive;
    if (r.ignoreDecimals === false) delete r.ignoreDecimals;
  }
  if (!c.encoding) c.encoding = 'auto';
  const map = {',': 'comma', '|': 'pipe', '\t': 'tab', ';': 'semicolon'};
  if (map[c.delimiter]) c.delimiter = map[c.delimiter];
  if (!c.delimiter) c.delimiter = 'auto';
  return c;
}

// ---- validation
function feedIssues(F, i) {
  const out = [], n = F.cfg.name || 'Dataset ' + (i + 1);
  if (!F.cfg.name) out.push(`Dataset ${i + 1}: give it a name`);
  if (!F.a && !F.aRef) out.push(`${n}: upload the baseline (A) file`);
  if (!F.b && !F.bRef) out.push(`${n}: upload the test run (B) file`);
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

const ENCODINGS = [['auto', 'Auto-detect (UTF-8 / UTF-16 BOM / windows-1252)'], ['UTF-8', 'UTF-8'], ['windows-1252', 'Windows-1252'], ['ISO-8859-1', 'ISO-8859-1 (Latin-1)'], ['UTF-16', 'UTF-16']];
const THOUSANDS = [['', 'Auto (the other of , and .)'], ['none', 'None'], [',', 'Comma ,'], ['.', 'Dot .'], [' ', 'Space'], ["'", "Apostrophe '"]];
const opt = (list, v) => list.map(([k, l]) => `<option value="${esc(k)}" ${String(v ?? '') === k ? 'selected' : ''}>${esc(l)}</option>`).join('');
const listTxt = a => (a || []).join(', ');
const parseList = s => String(s || '').split(/[,\n]/).map(x => x.trim()).filter(Boolean);

/** Number of advanced feed settings that differ from the defaults (shown on the disclosure). */
function advCount(c) {
  let n = 0;
  if (c.decimalSeparator === ',') n++;
  if (c.thousandsSeparator != null && c.thousandsSeparator !== '') n++;
  if (c.nullTokens && listTxt(c.nullTokens) !== 'NULL, N/A, NaN') n++;
  if (c.nullAsZero) n++;
  if (c.parenthesesNegative === false) n++;
  if (c.allowPercent === false) n++;
  if (c.toleranceMode && c.toleranceMode !== 'ANY') n++;
  if (c.tolerancePctBase && c.tolerancePctBase !== 'BASELINE') n++;
  if (c.roundingMode && c.roundingMode !== 'HALF_UP') n++;
  if (c.dateFormats && c.dateFormats.length) n++;
  return n;
}

function renderFeed(F) {
  const el = $('#feed');
  const c = F.cfg;
  const idx = S.feeds.indexOf(F);
  const customDelim = !['auto', 'comma', 'pipe', 'tab', 'semicolon'].includes(c.delimiter);
  const iss = S.tried ? feedIssues(F, idx) : [];
  const sheets = [...new Set([...((F.a && F.a.sheets) || []), ...((F.b && F.b.sheets) || [])])];
  const excel = (F.a && F.a.excel) || (F.b && F.b.excel);
  const nAdv = advCount(c);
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
      ${excel && sheets.length ? `<label class="f">Excel sheet<select class="sheet"><option value="">first sheet</option>${sheets.map(sh => `<option ${sh === c.sheet ? 'selected' : ''}>${esc(sh)}</option>`).join('')}</select></label>`
        : `<label class="f">Excel sheet<input type="text" class="sheet" size="12" value="${esc(c.sheet || '')}" placeholder="first sheet"></label>`}
      <label class="f">Encoding<select class="enc">${opt(ENCODINGS.concat(ENCODINGS.some(e => e[0] === c.encoding) ? [] : [[c.encoding, c.encoding]]), c.encoding || 'auto')}</select></label>
    </div>
    <div class="row">${fileBox(F, 'a', 'Baseline (A)')}${fileBox(F, 'b', 'Test run (B)')}</div>
    <div class="row">
      <label class="f">Columns without a rule are compared as<select class="dtype">${TYPES.slice(0, 2).map(t => `<option value="${t}" ${t === c.defaultType ? 'selected' : ''}>${TYPE_TXT[t]}</option>`).join('')}</select></label>
      <label class="f">Default numeric tolerance<input type="number" step="any" min="0" class="dtol" value="${c.defaultTolerance || 0}"></label>
      <label><input type="checkbox" class="dci" ${c.caseInsensitive ? 'checked' : ''}> Text case-insensitive by default</label>
      <label><input type="checkbox" class="dtrim" ${c.trim !== false ? 'checked' : ''}> Trim spaces</label>
    </div>
    <div class="row"><label title="When many rows share the same key, they are folded into one row per key before comparing">
      <input type="checkbox" class="dups" ${c.allowDuplicateKeys ? 'checked' : ''}> <b>Key is not unique</b>: consolidate rows that share a key
      <span class="muted small">(text columns become a set of distinct values, numbers are summed/averaged/etc., and the row count per key is compared)</span></label></div>
    <div class="row"><label title="${idx === 0 ? 'The first dataset is where results start, so it is always diffed in full' : 'Only the rows a user drills into (or that root-cause analysis needs) are compared'}">
      <input type="checkbox" class="ondemand" ${F.onDemand && idx > 0 ? 'checked' : ''} ${idx === 0 ? 'disabled' : ''}> <b>Diff on demand</b> (only when drilled into)
      <span class="muted small">${idx === 0 ? 'not available for the first dataset' : 'for large reference or detail data: skips the full diff; rows are compared when someone opens them'}</span></label></div>
    <details class="adv" ${nAdv ? 'open' : ''}><summary><b>Advanced: number format, nulls, tolerance and dates</b> ${nAdv ? `<span class="chip">${nAdv} set</span>` : '<span class="muted small">defaults</span>'}</summary>
      <div class="row" style="margin-top:8px">
        <label class="f">Decimal separator<select data-fk="decimalSeparator">${opt([['.', 'Dot . (1234.5)'], [',', 'Comma , (1234,5)']], c.decimalSeparator || '.')}</select></label>
        <label class="f">Thousands separator<select data-fk="thousandsSeparator">${opt(THOUSANDS, c.thousandsSeparator == null || c.thousandsSeparator === 'auto' ? '' : c.thousandsSeparator === '' ? 'none' : c.thousandsSeparator)}</select></label>
        <label class="f" style="min-width:220px">Null tokens <span class="muted">(comma separated; blank is always null)</span><input type="text" data-fk="nullTokens" value="${esc(listTxt(c.nullTokens || ['NULL', 'N/A', 'NaN']))}"></label>
        <label><input type="checkbox" data-fk="nullAsZero" ${c.nullAsZero ? 'checked' : ''}> Null = 0 <span class="muted small">(blank vs 0 is a match)</span></label>
      </div>
      <div class="row">
        <label><input type="checkbox" data-fk="parenthesesNegative" ${c.parenthesesNegative !== false ? 'checked' : ''}> (12.5) means −12.5</label>
        <label><input type="checkbox" data-fk="allowPercent" ${c.allowPercent !== false ? 'checked' : ''}> Allow a trailing % (5% reads as 5)</label>
        <label class="f">With both tolerances, a number matches when within<select data-fk="toleranceMode">${opt([['ANY', 'either one (ANY)'], ['ALL', 'both (ALL)']], c.toleranceMode || 'ANY')}</select></label>
        <label class="f">% tolerance measured against<select data-fk="tolerancePctBase">${opt([['BASELINE', 'the baseline value'], ['MAX', 'max(|A|, |B|)']], c.tolerancePctBase || 'BASELINE')}</select></label>
        <label class="f">Rounding<select data-fk="roundingMode">${opt([['HALF_UP', 'Half up'], ['HALF_EVEN', 'Half even (banker’s)'], ['DOWN', 'Down (truncate)']], c.roundingMode || 'HALF_UP')}</select></label>
        <label class="f" style="min-width:240px">Date formats <span class="muted">(default ISO; e.g. dd/MM/yyyy)</span><input type="text" data-fk="dateFormats" value="${esc(listTxt(c.dateFormats))}" placeholder="yyyy-MM-dd, dd/MM/yyyy"></label>
      </div>
      <p class="small muted">A value that does not parse under these settings is never silently matched: it is counted as a data-quality error. Each setting can be overridden per column (“More…”).</p>
    </details>
    ${iss.length ? `<ul class="issues">${iss.map(x => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
    <div class="cols"></div>
    <div class="row" style="margin-top:10px"><button type="button" class="btn ghost savefeed" ${needs('ADMIN')}>Save feed definition</button>
      <span class="muted small">Saves name, format, key and column rules so the dataset can be picked next time${can('ADMIN') ? '' : ' (needs the ADMIN role)'}.</span></div>
  </div>`;
  const q = s => $(s, el);
  if (q('#rmfeed')) q('#rmfeed').onclick = async () => {
    if (!await appConfirm('Remove dataset "' + (c.name || idx + 1) + '" and its links?', {title: 'Remove dataset', okText: 'Remove', danger: true})) return;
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
  q('.enc').onchange = e => { c.encoding = e.target.value; };
  q('.dtype').onchange = e => { c.defaultType = e.target.value; renderCols(F); };
  q('.dtol').onchange = e => c.defaultTolerance = Math.max(0, +e.target.value || 0);
  q('.dci').onchange = e => c.caseInsensitive = e.target.checked;
  q('.dtrim').onchange = e => c.trim = e.target.checked;
  q('.dups').onchange = e => {
    c.allowDuplicateKeys = e.target.checked;
    // consolidating: prices / ratios are averaged per key, not summed
    if (c.allowDuplicateKeys) for (const [h, r] of Object.entries(c.columns)) if (r && r.type === 'NUMERIC' && RATIO_NAME.test(h) && (!r.aggregate || r.aggregate === 'AUTO')) { r.aggregate = 'AVG'; r.rollup = 'NONE'; }
    renderCols(F);
  };
  q('.ondemand').onchange = e => { F.onDemand = e.target.checked; };
  $$('[data-fk]', el).forEach(i => i.onchange = () => {
    const k = i.dataset.fk;
    if (i.type === 'checkbox') c[k] = i.checked;
    else if (k === 'nullTokens' || k === 'dateFormats') c[k] = parseList(i.value);
    else if (k === 'thousandsSeparator') c[k] = i.value === '' ? null : i.value;
    else c[k] = i.value;
    const n = advCount(c), sm = $('details.adv summary', el);
    sm.lastElementChild.outerHTML = n ? `<span class="chip">${n} set</span>` : '<span class="muted small">defaults</span>';
  });
  for (const side of ['a', 'b']) {
    q('.up-' + side).onchange = e => upload(F, side, e.target.files[0]);
    q('.sp-' + side).onclick = () => serverFile(F, side, q('.sv-' + side).value);
    q('.sv-' + side).onkeydown = e => { if (e.key === 'Enter') { e.preventDefault(); serverFile(F, side, q('.sv-' + side).value); } };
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

function fileBox(F, side, label) {
  const p = F[side], ref = F[side + 'Ref'];
  return `<div class="file ${p || ref ? 'ok' : ''}"><div class="muted small">${label}</div>
    ${p ? `<div class="name">${esc(p.fileName)}</div><div class="muted small">${fmtBytes(p.bytes)} · ${p.headers.length} columns
      ${p.excel ? ' · Excel' + (p.sheets && p.sheets.length > 1 ? ` (${p.sheets.length} sheets)` : '') : ' · delimiter ' + esc(p.delimiter === '\t' ? 'TAB' : p.delimiter)}</div>` : ref ? '' : '<div class="muted">No file yet</div>'}
    ${ref ? `<div class="small mono breakall" title="Read from this location when the reconciliation runs">${esc(ref)}</div>${p ? '' : '<div class="small warnc">Could not preview this location; it is used as is.</div>'}` : ''}
    <input type="file" class="up-${side}" aria-label="Upload ${label} file" accept=".csv,.txt,.dat,.psv,.tsv,.xlsx,.xls,.xlsm">
    <details class="small" style="margin-top:4px" ${ref ? 'open' : ''}><summary class="muted">or use a server / NAS path or S3 location</summary>
      <div class="row center" style="margin:4px 0 0"><input type="text" class="sv-${side}" size="34" value="${esc(ref || '')}" placeholder="path under the server input folder, or s3://bucket/key" aria-label="Server path or S3 location for ${label}">
      <button type="button" class="btn small ghost sp-${side}">Use</button></div></details></div>`;
}

async function afterFile(F, side, p, ref) {
  F[side] = p;
  F[side + 'Ref'] = ref || null;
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
  const t = toast('Uploading ' + file.name + '…');
  try { await afterFile(F, side, await api('/uploads', {method: 'POST', body: fd})); } catch (e) { toast('Upload failed: ' + e.message, true); } finally { t.remove(); }
}

async function serverFile(F, side, path) {
  if (!path) { toast('Enter a path first', true); return; }
  try { await afterFile(F, side, await postJson('/uploads/server-file', {path, delimiter: F.cfg.delimiter, sheet: F.cfg.sheet || ''}), path); }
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

/** Sample values of a column from both previews (non-blank, trimmed). */
function samplesOf(F, h) {
  const out = [];
  for (const p of [F.a, F.b]) {
    if (!p) continue;
    const i = p.headers.indexOf(h);
    if (i < 0) continue;
    for (const r of p.rows) { const v = String(r[i] ?? '').trim(); if (v) out.push({v, side: p === F.a ? 'A' : 'B', excel: !!p.excel}); }
  }
  return out;
}
const RE_INT = /^[-+]?\d+$/;
const RE_DOT = /^[-+]?(\d{1,3}(,\d{3})+|\d+)?\.\d+$|^[-+]?\d{1,3}(,\d{3})+$/;        // 1234.5, 1,234.50, 1,234
const RE_COMMA = /^[-+]?(\d{1,3}(\.\d{3})+|\d+)?,\d+$|^[-+]?\d{1,3}(\.\d{3})+$/;     // 1234,5, 1.234,50, 1.234
const DATE_FMTS = [[/^\d{4}-\d{2}-\d{2}$/, 'yyyy-MM-dd'], [/^\d{4}\/\d{2}\/\d{2}$/, 'yyyy/MM/dd'], [/^\d{2}\.\d{2}\.\d{4}$/, 'dd.MM.yyyy'],
  [/^\d{2}-[A-Za-z]{3}-\d{4}$/, 'dd-MMM-yyyy'], [/^\d{8}$/, 'yyyyMMdd']];
/** Ratio / price-like measures: a total over rows means nothing, so no rollup (and never a headline measure). */
const RATIO_NAME = /(price|px|rate|ratio|pct|percent|factor|weight|fx|yield|spread|haircut)$/i;
const TECH_ID = /^(lot|line|row|seq|sequence|record|rec|entry|load|batch|run|file|msg|message|event)_?(id|no|nr|num|number)?$/i;

/**
 * First guesses for a new dataset from the preview rows: technical columns ignored, numbers (dot or decimal comma),
 * dates and their formats, ratio-like measures without totals, and a business key (not a technical row id).
 * Each guess is listed in F.hints so the user sees what was assumed.
 */
function guessRules(F) {
  const c = F.cfg, p = F.a || F.b;
  if (!p) return;
  const hints = F.hints = F.hints || [];
  const cols = allColumns(F);
  const commaCols = [], dotCols = [];
  for (const h of cols) {
    if (c.columns[h] || c.ignoreColumns.includes(h) || c.keyColumns.includes(h)) continue;
    if (/^(load_ts|load_time|run_id|batch_id|job_id|timestamp|created_at|updated_at|inserted_at|etl_.*)$/i.test(h)) { c.ignoreColumns.push(h); continue; }
    const vals = samplesOf(F, h).filter(x => !(c.nullTokens || ['NULL', 'N/A', 'NaN']).some(t => t.toLowerCase() === x.v.toLowerCase()));
    if (!vals.length) continue;
    // dates (before numbers: 20261205 is also an integer)
    const fmts = new Set();
    const isDate = vals.every(x => { const f = DATE_FMTS.find(([re]) => re.test(x.v)) || (/^\d{2}\/\d{2}\/\d{4}$/.test(x.v) ? [null, 'dd/MM/yyyy'] : null); if (f) fmts.add(f[1]); return !!f; });
    if (isDate && (!fmts.has('yyyyMMdd') || /date|_dt$|day/i.test(h))) {
      if (fmts.has('dd/MM/yyyy') && vals.some(x => /^\d{2}\/\d{2}/.test(x.v) && +x.v.slice(3, 5) > 12)) { fmts.delete('dd/MM/yyyy'); fmts.add('MM/dd/yyyy'); }
      const r = {type: 'DATE', tolerance: 0};
      const nonIso = [...fmts].filter(f => f !== 'yyyy-MM-dd');
      if (nonIso.length) r.dateFormats = [...fmts];
      c.columns[h] = r;
      hints.push(`${h}: date${nonIso.length ? ' (' + [...fmts].join(', ') + ')' : ''}`);
      continue;
    }
    if (/(_id|^id|_code|^code|_key)$/i.test(h)) continue;
    const textVals = vals.filter(x => !x.excel || !RE_INT.test(x.v) && !/^[-+]?\d*\.\d+(E[-+]?\d+)?$/i.test(x.v));
    const nComma = textVals.filter(x => RE_COMMA.test(x.v) && !RE_INT.test(x.v)).length;
    const nDot = textVals.filter(x => RE_DOT.test(x.v) && !RE_INT.test(x.v)).length;
    const numericLike = vals.every(x => RE_INT.test(x.v) || RE_DOT.test(x.v) || RE_COMMA.test(x.v) || /^[-+]?\d*\.\d+(E[-+]?\d+)?$/i.test(x.v) || /^\(?[-+]?[\d.,]+\)?%?$/.test(x.v));
    if (!numericLike && !p.looksNumeric[h]) continue;
    const r = {type: 'NUMERIC', tolerance: c.defaultTolerance || 0};
    // a value like 1.234 is ambiguous: decide by the unambiguous ones (1234,5 / 1.234,50 vs 1234.5)
    const commaOnly = textVals.filter(x => /,\d{1,2}$|,\d{4,}$|\.\d{3},/.test(x.v)).length;
    const dotOnly = textVals.filter(x => /\.\d{1,2}$|\.\d{4,}$|,\d{3}\./.test(x.v)).length;
    if (commaOnly && !dotOnly) commaCols.push(h); else if (nDot && !nComma) dotCols.push(h); else if (dotOnly) dotCols.push(h);
    if (RATIO_NAME.test(h)) { r.rollup = 'NONE'; hints.push(`${h}: price / ratio, so no total (rollup none)`); }
    c.columns[h] = r;
  }
  // decimal comma: feed-wide when no column uses a decimal dot, else per column
  if (commaCols.length) {
    if (!dotCols.length) {
      if (c.decimalSeparator !== ',') hints.push(`decimal comma detected (${commaCols.slice(0, 4).join(', ')}): decimal separator set to “,” for the dataset`);
      c.decimalSeparator = ',';
    } else {
      commaCols.forEach(h => { c.columns[h].decimalSeparator = ','; });
      hints.push(`decimal comma in ${commaCols.join(', ')} (other columns use a dot): set per column`);
    }
  } else if ((F.a && F.a.delimiter === ';' || F.b && F.b.delimiter === ';') && c.decimalSeparator !== ',') {
    hints.push('the file uses “;” as delimiter, which usually goes with a decimal comma: check Advanced → Decimal separator');
  }
  if (!c.keyColumns.length) {
    const key = guessKey(F, cols);
    if (key.cols.length) {
      c.keyColumns = key.cols;
      hints.push(`key ${key.cols.join(' + ')}${key.why ? ' (' + key.why + ')' : ''}`);
      if (key.dups) hints.push(`${key.dups} rows of the preview share a key ${key.cols.join(' + ')}: tick “Key is not unique” to consolidate them, or add a key column`);
    }
  }
}

/** Business key: <name>_id, a trade / deal id, or business identifiers (account, isin …), never a technical row id (lot_id, line_no …). */
function guessKey(F, cols) {
  const c = F.cfg;
  const base = (c.name || '').toLowerCase().replace(/^basel_/, '').replace(/s$/, '');
  const tech = h => TECH_ID.test(h);
  let k = cols.find(h => h.toLowerCase() === base + '_id' && !tech(h)) || cols.find(h => /^(id|trade_?id|deal_?id|contract_?id|position_?id|.*_key)$/i.test(h));
  let out = k ? [k] : [];
  let why = k ? '' : null;
  if (!out.length) {
    const biz = cols.filter(h => /^(account|account_?(id|no|number)|portfolio(_?id)?|book(_?id)?|desk_?id|entity(_?id)?|counterparty(_?id)?|customer(_?id)?|client(_?id)?|isin|cusip|sedol|figi|ticker|instrument(_?id)?|security(_?id)?|currency|ccy)$/i.test(h));
    if (biz.length) { out = biz.filter(h => !/^(currency|ccy)$/i.test(h)).slice(0, 3); if (!out.length) out = biz.slice(0, 1); why = 'business identifiers' + (cols.some(tech) ? '; ' + cols.filter(tech).join(', ') + ' looks like a technical row id' : ''); }
  }
  if (!out.length) { k = cols.find(h => /_id$/i.test(h) && !tech(h)) || cols.find(h => /_id$/i.test(h)); if (k) out = [k]; }
  // uniqueness in the preview (per side)
  let dups = 0;
  for (const p of [F.a, F.b]) {
    if (!p || !out.length) continue;
    const idx = out.map(h => p.headers.indexOf(h));
    if (idx.some(i => i < 0)) continue;
    const seen = new Set();
    for (const r of p.rows) { const kk = idx.map(i => r[i]).join('\u0001'); if (seen.has(kk)) dups++; else seen.add(kk); }
  }
  return {cols: out, why, dups};
}

function ruleOf(c, col) {
  if (c.ignoreColumns.includes(col)) return {type: 'IGNORE'};
  return c.columns[col] || {type: c.defaultType, tolerance: c.defaultTolerance, caseInsensitive: c.caseInsensitive, _default: true};
}

const COL_ADV_KEYS = ['decimalSeparator', 'thousandsSeparator', 'nullTokens', 'nullAsZero', 'parenthesesNegative', 'allowPercent', 'toleranceMode', 'tolerancePctBase',
  'roundingMode', 'rollup', 'dateFormats', 'dateFormatsA', 'dateFormatsB', 'trueTokens', 'falseTokens', 'valueMap', 'valueMapA', 'valueMapB'];
const colAdvCount = r => COL_ADV_KEYS.filter(k => r[k] != null && !(Array.isArray(r[k]) && !r[k].length) && !(typeof r[k] === 'object' && !Array.isArray(r[k]) && !Object.keys(r[k]).length)).length;
const tolLabel = t => t === 'DATE' ? 'days' : t === 'DATETIME' ? 'seconds' : '';

function renderCols(F) {
  const el = $('#feed .cols');
  const cols = allColumns(F);
  const c = F.cfg;
  if (!cols.length) { el.innerHTML = '<div class="infobox small">Upload both files to choose the key and the compare rule of each column.</div>'; return; }
  const sample = (p, h) => { if (!p) return ''; const i = p.headers.indexOf(h); return i < 0 ? '<span class="worse small">missing</span>' : esc(p.rows[0] ? p.rows[0][i] : ''); };
  el.innerHTML = `<h3>Key and column rules</h3>
    ${(F.hints || []).length ? `<div class="infobox small guesses"><b>Guessed from the files</b> (change anything below): <ul>${[...new Set(F.hints)].map(x => `<li>${esc(x)}</li>`).join('')}</ul></div>` : ''}
    <div class="tablewrap" style="max-height:460px"><table class="coltable"><thead><tr>
    <th>Column</th><th>Sample A</th><th>Sample B</th><th>Key</th><th>Compare as</th><th>Tolerance</th><th>Tolerance %</th><th>Round to dp</th>
    <th>Ignore decimals</th><th>Case-insensitive</th>${c.allowDuplicateKeys ? '<th>Consolidate rows by</th>' : ''}<th>More</th></tr></thead><tbody>
    ${cols.map(h => {
      const r = ruleOf(c, h), key = c.keyColumns.includes(h), num = r.type === 'NUMERIC', txt = r.type === 'TEXT', dt = r.type === 'DATE' || r.type === 'DATETIME';
      const nAdv = colAdvCount(r);
      return `<tr data-c="${esc(h)}" class="${key ? 'keyrow' : ''} ${r.type === 'IGNORE' ? 'ign' : ''}">
        <td><b>${esc(h)}</b></td><td>${sample(F.a, h)}</td><td>${sample(F.b, h)}</td>
        <td><input type="checkbox" data-k="key" ${key ? 'checked' : ''} aria-label="${esc(h)} is part of the key"></td>
        <td>${key ? '<span class="muted">join key</span>' : `<select data-k="type" aria-label="Compare ${esc(h)} as">${TYPES.map(t => `<option value="${t}" ${t === r.type ? 'selected' : ''}>${TYPE_TXT[t]}</option>`).join('')}</select>`}</td>
        <td>${(num || dt) && !key ? `<span class="nowrap"><input type="number" step="any" min="0" data-k="tolerance" value="${r.tolerance || 0}" aria-label="${dt ? 'Tolerance in ' + tolLabel(r.type) : 'Absolute tolerance'} for ${esc(h)}"> <span class="small muted">${tolLabel(r.type)}</span></span>` : ''}</td>
        <td>${num && !key ? `<input type="number" step="any" min="0" data-k="tolerancePct" value="${r.tolerancePct ?? ''}" placeholder="off" aria-label="Percent tolerance for ${esc(h)}">` : ''}</td>
        <td>${num && !key ? `<input type="number" step="1" min="0" data-k="round" value="${r.round ?? ''}" placeholder="off" aria-label="Round ${esc(h)} to decimals">` : ''}</td>
        <td>${num && !key ? `<input type="checkbox" data-k="ignoreDecimals" ${r.ignoreDecimals ? 'checked' : ''} aria-label="Ignore decimals of ${esc(h)}">` : ''}</td>
        <td>${txt && !key ? `<input type="checkbox" data-k="caseInsensitive" ${r.caseInsensitive ? 'checked' : ''} aria-label="Case-insensitive ${esc(h)}">` : ''}</td>
        ${c.allowDuplicateKeys ? `<td>${key || r.type === 'IGNORE' ? '' : `<select data-k="aggregate" aria-label="Consolidate ${esc(h)} by">${(num ? AGG_NUM : AGG_TXT).map(([v, l]) => `<option value="${v}" ${(r.aggregate || 'AUTO') === v ? 'selected' : ''}>${l}</option>`).join('')}</select>`}</td>` : ''}
        <td>${key || r.type === 'IGNORE' ? '' : `<button type="button" class="btn small ghost" data-k="more" aria-label="More options for ${esc(h)}">More…${nAdv ? ` <span class="chip">${nAdv}</span>` : ''}</button>`}</td></tr>`;
    }).join('')}</tbody></table></div>
    <p class="muted small">Key columns join A and B (tick several for a composite key).${c.allowDuplicateKeys ? ' Rows sharing a key are consolidated first: one distinct value stays as it is, several become a set {x; y} and the sets are compared; numbers use the chosen aggregate; a row_count column is added.' : ''}
      Tolerance 0 = exact; for dates in days, for date + time in seconds. A number matches if it is within the absolute <i>${c.toleranceMode === 'ALL' ? 'and' : 'or'}</i> the % tolerance. Ignore decimals compares only the whole-number part.
      “More…” sets formats per side, yes/no tokens, value maps (e.g. AA- → AA) and totals (rollup). Run/load technical columns (load_ts, run_id, …) are set to Ignore automatically.</p>`;
  $$('tr[data-c]', el).forEach(tr => {
    const h = tr.dataset.c;
    $$('[data-k]', tr).forEach(inp => {
      if (inp.dataset.k === 'more') { inp.onclick = () => columnDialog(F, h); return; }
      inp.onchange = () => {
        const k = inp.dataset.k;
        if (k === 'key') {
          c.keyColumns = inp.checked ? [...c.keyColumns, h] : c.keyColumns.filter(x => x !== h);
          renderCols(F); refreshFeedTab(F); return;
        }
        if (k === 'type') {
          c.ignoreColumns = c.ignoreColumns.filter(x => x !== h);
          if (inp.value === 'IGNORE') { c.ignoreColumns.push(h); delete c.columns[h]; }
          else c.columns[h] = {...(c.columns[h] || {tolerance: inp.value === 'NUMERIC' ? c.defaultTolerance : 0}), type: inp.value};
          if (inp.value !== 'NUMERIC' && c.columns[h]) { delete c.columns[h].tolerancePct; delete c.columns[h].round; delete c.columns[h].ignoreDecimals; }
          renderCols(F); return;
        }
        const r = c.columns[h] = {...ruleOf(c, h)};
        delete r._default;
        if (k === 'aggregate') {
          r[k] = inp.value;
          // an averaged / min / max value has no meaningful total: no rollup, so it is never the headline measure
          if (['AVG', 'MIN', 'MAX'].includes(inp.value) && r.rollup == null) { r.rollup = 'NONE'; toast(`${h}: ${inp.value.toLowerCase()} per key, so no total (rollup none)`); }
        }
        else if (inp.type === 'checkbox') r[k] = inp.checked;
        else r[k] = inp.value === '' ? null : Math.max(0, +inp.value);
        if (k === 'tolerance' && r[k] == null) r[k] = 0;
      };
    });
  });
}

/** Value map text: one "from => to" per line. */
const mapToText = m => Object.entries(m || {}).map(([k, v]) => `${k} => ${v}`).join('\n');
function textToMap(t) {
  const m = {};
  for (const line of String(t || '').split('\n')) {
    const i = line.indexOf('=>');
    if (i < 0) continue;
    const k = line.slice(0, i).trim(), v = line.slice(i + 2).trim();
    if (k) m[k] = v;
  }
  return Object.keys(m).length ? m : null;
}

/** Per-column advanced rule: number format overrides, rollup, date formats per side, boolean tokens, value maps. */
function columnDialog(F, h) {
  const c = F.cfg;
  const r = {...ruleOf(c, h)};
  delete r._default;
  const t = r.type;
  const num = t === 'NUMERIC', dt = t === 'DATE' || t === 'DATETIME', bool = t === 'BOOLEAN';
  const inh = 'feed setting';
  openDialog(`<form id="colf"><h2 id="dlg-title">Column ${esc(h)} <span class="badge">${esc(TYPE_TXT[t])}</span></h2>
    ${num ? `<fieldset><legend>Number format and tolerance</legend><div class="row">
      <label class="f">Decimal separator<select data-ck="decimalSeparator">${opt([['', inh], ['.', 'Dot .'], [',', 'Comma ,']], r.decimalSeparator ?? '')}</select></label>
      <label class="f">Thousands separator<select data-ck="thousandsSeparator">${opt([['', inh], ['auto', 'Auto'], ...THOUSANDS.slice(1)], r.thousandsSeparator ?? '')}</select></label>
      <label class="f">Null = 0<select data-ck="nullAsZero">${opt([['', inh], ['true', 'Yes'], ['false', 'No']], r.nullAsZero == null ? '' : String(r.nullAsZero))}</select></label>
      <label class="f">Tolerance mode<select data-ck="toleranceMode">${opt([['', inh], ['ANY', 'within either (ANY)'], ['ALL', 'within both (ALL)']], r.toleranceMode ?? '')}</select></label>
      <label class="f">% measured against<select data-ck="tolerancePctBase">${opt([['', inh], ['BASELINE', 'baseline'], ['MAX', 'max(|A|,|B|)']], r.tolerancePctBase ?? '')}</select></label>
      <label class="f">Rounding<select data-ck="roundingMode">${opt([['', inh], ['HALF_UP', 'Half up'], ['HALF_EVEN', 'Half even'], ['DOWN', 'Down']], r.roundingMode ?? '')}</select></label>
      <label class="f">Totals (rollup)<select data-ck="rollup">${opt([['', 'Auto (sum; none for *_pct, *ratio, *rate)'], ['SUM', 'Sum'], ['NONE', 'No total (ratio / percentage)']], r.rollup ?? '')}</select></label>
      </div></fieldset>` : ''}
    ${dt ? `<fieldset><legend>${t === 'DATE' ? 'Date' : 'Date + time'} formats <span class="muted small">(java.time patterns, comma separated, tried in order; empty = ${c.dateFormats && c.dateFormats.length ? 'feed setting' : 'ISO'})</span></legend><div class="row">
      <label class="f" style="flex:1">Both sides<input type="text" data-ck="dateFormats" value="${esc(listTxt(r.dateFormats))}" placeholder="${t === 'DATE' ? 'yyyy-MM-dd, dd/MM/yyyy' : 'yyyy-MM-dd HH:mm:ss'}"></label>
      <label class="f" style="flex:1">Baseline (A) only<input type="text" data-ck="dateFormatsA" value="${esc(listTxt(r.dateFormatsA))}"></label>
      <label class="f" style="flex:1">Test run (B) only<input type="text" data-ck="dateFormatsB" value="${esc(listTxt(r.dateFormatsB))}"></label></div>
      <p class="small muted">Tolerance (in the table) is in ${tolLabel(t)}. Time-zone offsets are normalised to UTC.</p></fieldset>` : ''}
    ${bool ? `<fieldset><legend>Yes / no tokens <span class="muted small">(case-insensitive; defaults Y, YES, TRUE, T, 1 / N, NO, FALSE, F, 0)</span></legend><div class="row">
      <label class="f" style="flex:1">True<input type="text" data-ck="trueTokens" value="${esc(listTxt(r.trueTokens))}" placeholder="Y, YES, TRUE, T, 1"></label>
      <label class="f" style="flex:1">False<input type="text" data-ck="falseTokens" value="${esc(listTxt(r.falseTokens))}" placeholder="N, NO, FALSE, F, 0"></label></div></fieldset>` : ''}
    <fieldset><legend>Value map <span class="muted small">(applied before comparing; one <code>from =&gt; to</code> per line)</span></legend><div class="row">
      <label class="f" style="flex:1">Both sides<textarea rows="4" data-ck="valueMap" placeholder="AA- => AA&#10;LEGACY1 => NEW1">${esc(mapToText(r.valueMap))}</textarea></label>
      <label class="f" style="flex:1">Baseline (A) only<textarea rows="4" data-ck="valueMapA">${esc(mapToText(r.valueMapA))}</textarea></label>
      <label class="f" style="flex:1">Test run (B) only<textarea rows="4" data-ck="valueMapB">${esc(mapToText(r.valueMapB))}</textarea></label></div>
      <p class="small muted">Side maps are applied first, then the both-sides map.</p></fieldset>
    <div class="dlg-actions"><button type="button" class="btn ghost" data-close>Cancel</button><button type="submit" class="btn">Apply</button></div></form>`, 'wide');
  $('#colf').onsubmit = e => {
    e.preventDefault();
    for (const i of $$('[data-ck]', $('#colf'))) {
      const k = i.dataset.ck, v = i.value.trim();
      if (/^valueMap/.test(k)) r[k] = textToMap(i.value);
      else if (/Formats|Tokens/.test(k)) r[k] = v ? parseList(v) : null;
      else if (k === 'nullAsZero') r[k] = v === '' ? null : v === 'true';
      else r[k] = v === '' ? null : i.value;
    }
    c.columns[h] = compact(r);
    c.ignoreColumns = c.ignoreColumns.filter(x => x !== h);
    closeDialog();
    renderCols(F);
  };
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
  for (const k of Object.keys(c.columns)) { delete c.columns[k]._default; compact(c.columns[k]); if (c.keyColumns.includes(k)) delete c.columns[k]; }
  if (c.thousandsSeparator == null) delete c.thousandsSeparator;
  if (!c.dateFormats || !c.dateFormats.length) delete c.dateFormats;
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
        ${isLookupLink(L) ? `<label class="f depcols" style="grid-column:1/-1"><span>Columns of ${esc((byId(L.from) || {cfg: {}}).cfg.name || 'the from dataset')} that depend on this reference (optional)</span>
          <input type="text" data-k="dep" list="dep-${i}" value="${esc((L.dependentColumns || []).join(', '))}" placeholder="e.g. collateral_value · empty = worked out from the data">
          <datalist id="dep-${i}">${allColumns(byId(L.from) || {a: null, b: null}).filter(c => !L.fromColumns.includes(c)).map(c => `<option value="${esc(c)}">`).join('')}</datalist>
          <span class="small muted">Root-cause attribution: a ${esc((byId(L.from) || {cfg: {}}).cfg.name || 'from')} row is only blamed on a changed ${esc((byId(L.to) || {cfg: {}}).cfg.name || 'reference')} row
            when one of these columns changed too (e.g. a trade's collateral_value for a collateral haircut). Leave empty to infer them from the run
            (columns that move with the reference in most rows). Separate with commas.</span></label>` : ''}
        ${iss.length ? `<ul class="issues" style="grid-column:1/-1">${iss.map(x => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
      </div>`;
    }).join('') : '<div class="empty">No links yet. Without links each dataset is compared on its own.</div>'}
  </div>${navButtons(1, 3)}`;
  const derivedFeeds = S.feeds.filter(F => S.links.some(l => l.from === feedIdOf(F) && isLookupLink(l)));
  if (derivedFeeds.length) $('#step .panel').insertAdjacentHTML('beforeend', `<h3 style="margin-top:14px">Calculated columns (optional)</h3>
    <p class="small muted">Columns computed from a row's own inputs and its reference data (e.g. rwa = ead × risk_weight_pct). They are not counted as the row's
      “own” change when a reference row explains the move. Empty = worked out from the run.</p>
    ${derivedFeeds.map(F => `<label class="f"><span>${esc(F.cfg.name || feedIdOf(F))}</span><input type="text" data-derived="${esc(feedIdOf(F))}" value="${esc((F.derivedColumns || []).join(', '))}" placeholder="e.g. rwa, ead"></label>`).join('')}`);
  $$('[data-derived]').forEach(inp => inp.onchange = () => {
    const F = S.feeds.find(x => feedIdOf(x) === inp.dataset.derived), v = inp.value.split(',').map(x => x.trim()).filter(Boolean);
    if (F) F.derivedColumns = v.length ? v : null;
  });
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
      else if (k === 'dep') inp.onchange = () => { const v = inp.value.split(',').map(x => x.trim()).filter(Boolean); L.dependentColumns = v.length ? v : null; };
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

/** A lookup link points at the full key of its target (trade → its collateral): only those get dependent columns. */
function isLookupLink(L) {
  const B = S.feeds.find(F => feedIdOf(F) === L.to);
  return !!(B && L.toColumns.length && L.toColumns.every(Boolean) && sameCols(L.toColumns, B.cfg.keyColumns));
}

// ---- step 3: review & run
function renderReviewStep() {
  const el = $('#step');
  const iss = allIssues();
  const all = [...iss.feeds, ...iss.links];
  if (!S.name.trim()) all.unshift('Give the reconciliation a name');
  const pseudo = {feeds: S.feeds.map((F, i) => ({id: feedIdOf(F), name: F.cfg.name || feedIdOf(F), keyColumns: F.cfg.keyColumns, onDemand: F.onDemand && i > 0, status: F.onDemand && i > 0 ? 'ON_DEMAND' : '', summary: {}})),
    links: S.links.filter(l => l.from && l.to).map((l, i) => ({...l, id: 'l' + i}))};
  el.innerHTML = `<div class="grid-60">
    <section class="panel"><h2>Datasets and links</h2>
      ${lineageHtml(pseudo, {compact: true, static: true})}
      <table style="margin-top:12px"><thead><tr><th>Dataset</th><th>Baseline (A)</th><th>Test run (B)</th><th>Key</th><th>Rules</th></tr></thead><tbody>
      ${S.feeds.map(F => `<tr><td><b>${esc(F.cfg.name)}</b><div class="small muted">id ${esc(feedIdOf(F))}</div></td><td class="small breakall">${esc(F.aRef || (F.a ? F.a.fileName : '—'))}</td><td class="small breakall">${esc(F.bRef || (F.b ? F.b.fileName : '—'))}</td>
        <td>${esc(F.cfg.keyColumns.join(' + '))}${F.cfg.allowDuplicateKeys ? '<div class="small muted">not unique: consolidated</div>' : ''}</td>
        <td class="wrap small">${Object.keys(F.cfg.columns).length} column rules, ${F.cfg.ignoreColumns.length} ignored${advCount(F.cfg) ? ', ' + plural(advCount(F.cfg), 'advanced setting') : ''}
          ${F.cfg.encoding && F.cfg.encoding !== 'auto' ? '<br>encoding ' + esc(F.cfg.encoding) : ''}${F.onDemand && S.feeds.indexOf(F) > 0 ? '<br><span class="badge ON_DEMAND">diff on demand</span>' : ''}</td></tr>`).join('')}</tbody></table>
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
    feeds: S.feeds.map(F => ({id: feedIdOf(F), config: feedPayload(F), baseline: F.aRef || F.a.uploadId, testrun: F.bRef || F.b.uploadId, onDemand: !!F.onDemand && S.feeds.indexOf(F) > 0,
      derivedColumns: F.derivedColumns && F.derivedColumns.length ? F.derivedColumns : null})),
    links: S.links.map(l => ({from: l.from, to: l.to, fromColumns: l.fromColumns, toColumns: l.toColumns, label: l.label || null,
      dependentColumns: l.dependentColumns && l.dependentColumns.length ? l.dependentColumns : null}))
  };
  $('#run').disabled = true;
  try {
    const j = await postJson('/jobs', setup);
    location.hash = '#/job/' + j.id;
  } catch (e) { toast(e.message, true); $('#run').disabled = false; }
}

