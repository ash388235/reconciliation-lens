'use strict';
/*
 * Lists and administration: reconciliation history, saved feeds, templates (versions, rules, runs with new sources)
 * and the audit trail. Uses helpers from app.js and review.js.
 */

// ================================================================ history
async function showHistory() {
  const seq = renderSeq;
  app.innerHTML = '<div class="loading">Loading…</div>';
  let jobs;
  try { jobs = await api('/jobs?withSignoff=true'); } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)}</div>`; return; }
  if (seq !== renderSeq) return;
  const render = filter => {
    const list = jobs.filter(j => !filter || JSON.stringify([j.name, j.id, j.runBy, j.template]).toLowerCase().includes(filter));
    $('#hist').innerHTML = list.length ? `<div style="overflow-x:auto"><table><thead><tr><th>Name</th><th>Run</th><th>Datasets</th><th>Run by</th><th>Started</th><th>Sign-off</th><th>Id</th>${can('ADMIN') ? '<th><span class="sr">Actions</span></th>' : ''}</tr></thead><tbody>
    ${list.map(j => `<tr class="clickable" tabindex="0" data-id="${esc(j.id)}"><td class="wrap"><a href="#/job/${esc(j.id)}">${esc(j.name || '(unnamed)')}</a>
        ${j.template ? `<div class="small muted">template ${esc(j.template)} v${esc(j.templateVersion)}</div>` : ''}</td>
      <td><span class="badge ${j.status}">${j.status}</span></td>
      <td class="wrap">${(j.feeds || []).map(f => `<span class="chip">${esc(pretty(f.name || f.id))} ${f.status ? `<span class="badge ${f.status}">${f.status === 'ON_DEMAND' ? 'ON DEMAND' : f.status}</span>` : ''}</span>`).join(' ')}</td>
      <td>${esc(j.runBy || '')}</td>
      <td class="nowrap">${esc(fmtTime(j.created))}</td>
      <td>${j.status === 'DONE' && j.signoff ? signoffBadge(j.signoff) : ''}</td>
      <td class="muted small mono">${esc(j.id)}</td>
      ${can('ADMIN') ? `<td><button type="button" class="btn small danger" data-del="${esc(j.id)}" aria-label="Delete reconciliation ${esc(j.name)}">Delete</button></td>` : ''}</tr>`).join('')}</tbody></table></div>`
      : (jobs.length ? '<div class="empty">No reconciliation matches.</div>' : `<div class="empty"><p>No reconciliations yet.</p>${can('ANALYST') ? `<p><a class="btn" href="#/new">Set one up</a> or click <b>Run demo</b> above to try the Basel sample (portfolio → trades → collateral → securities).</p>` : '<p>Ask an analyst to run one.</p>'}</div>`);
    $$('#hist tr[data-id]').forEach(tr => {
      tr.onclick = e => { if (!e.target.closest('a,button')) location.hash = '#/job/' + tr.dataset.id; };
      tr.onkeydown = e => { if (e.key === 'Enter' && e.target === tr) location.hash = '#/job/' + tr.dataset.id; };
    });
    $$('#hist [data-del]').forEach(b => b.onclick = async e => {
      e.stopPropagation();
      const j = jobs.find(x => x.id === b.dataset.del);
      if (!await appConfirm(`Delete reconciliation "${j.name}" (${j.id}) and its reviews? The audit trail keeps a record of the deletion.`, {title: 'Delete reconciliation', okText: 'Delete', danger: true})) return;
      try { await delApi('/jobs/' + encodeURIComponent(j.id)); invalidateJob(j.id); jobs = jobs.filter(x => x.id !== j.id); toast('Deleted ' + j.id); render(filter); }
      catch (err) { toast(err.message, true); }
    });
  };
  app.innerHTML = `<div class="pagehead"><div><h1>Reconciliations</h1><div class="sub">Baseline (A) vs test run (B) comparisons, newest first.</div></div>
      <div class="row" style="margin:0"><label class="f"><span class="sr">Filter</span><input type="text" id="hq" placeholder="Filter by name, id, user, template"></label>
      ${can('ANALYST') ? '<a class="btn" href="#/new">New reconciliation</a>' : ''}</div></div>
    <div class="panel" id="hist"></div>`;
  let t;
  $('#hq').oninput = e => { clearTimeout(t); t = setTimeout(() => render(e.target.value.toLowerCase()), 150); };
  render('');
}

// ================================================================ saved feeds
function ruleChips(f) {
  return Object.entries(f.columns || {}).map(([k, r]) => `<span class="chip">${esc(k)}: ${esc(String(r.type).toLowerCase())}${r.type === 'NUMERIC'
    ? (r.ignoreDecimals ? ', ignore decimals' : ' ±' + (r.tolerance || 0) + (r.tolerancePct != null ? ' / ' + r.tolerancePct + '%' : '') + (r.round != null ? ', round ' + r.round : ''))
    : r.type === 'DATE' || r.type === 'DATETIME' ? (r.tolerance ? ' ±' + r.tolerance + (r.type === 'DATE' ? 'd' : 's') : '') : (r.caseInsensitive ? ', case-insensitive' : '')}${r.aggregate && r.aggregate !== 'AUTO' ? ', ' + r.aggregate.toLowerCase() : ''}${r.valueMap || r.valueMapA || r.valueMapB ? ', value map' : ''}</span>`).join('');
}

async function showFeeds() {
  let feeds;
  try { feeds = await api('/feeds'); } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)}</div>`; return; }
  app.innerHTML = `<div class="pagehead"><div><h1>Saved feeds</h1><div class="sub">Dataset definitions (format, key, column rules) you can pick when setting up a reconciliation. Saving and deleting needs the ADMIN role.</div></div></div>
    <div class="panel">${feeds.length ? `<div style="overflow-x:auto"><table><thead><tr><th>Name</th><th>Format</th><th>Key</th><th>Duplicates</th><th>Not compared</th><th>Column rules</th>${can('ADMIN') ? '<th><span class="sr">Actions</span></th>' : ''}</tr></thead><tbody>
    ${feeds.map(f => `<tr><td><b>${esc(f.name)}</b></td><td class="small">${esc(f.delimiter === '\t' ? 'TAB' : f.delimiter)}${f.encoding && f.encoding !== 'auto' ? ' · ' + esc(f.encoding) : ''}${f.decimalSeparator === ',' ? ' · decimal comma' : ''}</td><td>${esc((f.keyColumns || []).join(' + '))}</td>
      <td>${f.allowDuplicateKeys ? 'consolidated' : 'unique key'}</td><td class="wrap">${esc((f.ignoreColumns || []).join(', '))}</td><td class="wrap">${ruleChips(f)}</td>
      ${can('ADMIN') ? `<td><button type="button" class="btn small danger" data-del="${esc(f.name)}">Delete</button></td>` : ''}</tr>`).join('')}</tbody></table></div>`
    : '<div class="empty">No saved feeds yet. Use “Save feed definition” in the setup wizard.</div>'}</div>`;
  $$('[data-del]').forEach(b => b.onclick = async () => {
    if (!await appConfirm('Delete saved feed "' + b.dataset.del + '"?', {title: 'Delete saved feed', okText: 'Delete', danger: true})) return;
    try { await delApi('/feeds/' + encodeURIComponent(b.dataset.del)); showFeeds(); } catch (e) { toast(e.message, true); }
  });
}

// ================================================================ templates
/** A path with the run's date in it becomes a pattern: 2026-12-05 → {date}, 20261205 → {date:yyyyMMdd}. */
function datePattern(path, job) {
  if (!path) return '';
  if (/\{[^}]+\}/.test(path)) return path;
  const p = path.replace(/(?<!\d)(20\d\d)-(0[1-9]|1[0-2])-([0-3]\d)(?!\d)/g, '{date}');
  return p !== path ? p : path.replace(/(?<!\d)(20\d\d)(0[1-9]|1[0-2])([0-3]\d)(?!\d)/g, '{date:yyyyMMdd}');
}

function saveTemplateDialog(job) {
  openDialog(`<form id="tplf"><h2 id="dlg-title">Save as template</h2>
    <p class="small muted">Saves this reconciliation's setup (datasets, column rules, links, on-demand flags and its input files as default sources)
      as a named template. Saving under an existing name adds a new version. Run it later on new files, with placeholders such as <code>{date}</code> in paths.</p>
    <label class="f req"><span>Template name</span><input type="text" id="tpl-n" value="${esc(job.template || job.name.replace(/\s*\d{4}-\d{2}-\d{2}.*$/, ''))}" maxlength="100"></label>
    <label class="f"><span>Comment (what changed in this version)</span><textarea id="tpl-c" rows="2" maxlength="1000"></textarea></label>
    <h3 style="margin-top:10px">Default sources for future runs</h3>
    <p class="small muted">Path or URL pattern per dataset, so a nightly run picks up that night's files: <code>{date}</code> is the run date (yyyy-MM-dd),
      <code>{date:yyyyMMdd}</code> any date pattern, <code>{name}</code> any parameter given at run time. Leave a box empty to keep this run's file
      (uploaded files are kept as fixed defaults).</p>
    <div class="tablewrap"><table class="tplsrc"><thead><tr><th>Dataset</th><th>Baseline (A)</th><th>Test run (B)</th></tr></thead><tbody>
      ${job.feeds.map(f => `<tr><td><b>${esc(feedName(job, f.id))}</b></td>${['baseline', 'testrun'].map(sd => {
        const s = f[sd] || {}, up = /\/uploads\//.test(s.location || '') || !s.location;
        const cur = up ? '' : String(s.location || '').replace(/^file:/, '');
        return `<td><input type="text" class="mono small" data-src="${esc(f.id)}" data-side="${sd}" value="${esc(datePattern(cur, job))}"
          placeholder="${esc(up ? 'uploaded: ' + (s.fileName || 'file') : 'keep ' + (s.fileName || 'current'))}" aria-label="${esc(feedName(job, f.id) + ' ' + sd)} source pattern"></td>`;
      }).join('')}</tr>`).join('')}</tbody></table></div>
    <div class="err small" id="tpl-err" role="alert"></div>
    <div class="dlg-actions"><button type="button" class="btn ghost" data-close>Cancel</button><button type="submit" class="btn">Save template</button></div></form>`, 'wide');
  $('#tpl-n').focus();
  $('#tplf').onsubmit = async e => {
    e.preventDefault();
    const name = $('#tpl-n').value.trim();
    if (!name) { $('#tpl-err').textContent = 'Give the template a name.'; return; }
    try {
      const sources = {};
      for (const i of $$('#tplf [data-src]')) {
        const v = i.value.trim();
        if (!v) continue;
        if ((v.match(/\{/g) || []).length !== (v.match(/\}/g) || []).length) { $('#tpl-err').textContent = 'Unbalanced { } in ' + v; i.focus(); return; }
        (sources[i.dataset.src] = sources[i.dataset.src] || {})[i.dataset.side] = v;
      }
      const t = await postJson('/templates', {name, comment: $('#tpl-c').value.trim(), fromJob: job.id, sources: Object.keys(sources).length ? sources : null});
      closeDialog();
      toast(`Saved template "${t.name}" version ${t.version}`);
      location.hash = '#/template/' + encodeURIComponent(t.name);
    } catch (err) { $('#tpl-err').textContent = err.message; }
  };
}

async function showTemplates() {
  const seq = renderSeq;
  app.innerHTML = '<div class="loading">Loading…</div>';
  let list;
  try { list = await api('/templates'); } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)}</div>`; return; }
  if (seq !== renderSeq) return;
  app.innerHTML = `<div class="pagehead"><div><h1>Templates</h1><div class="sub">Saved, versioned reconciliation setups with explanation rules. Run one on tonight's files; rules review known differences automatically.</div></div></div>
    <div class="panel">${list.length ? `<div style="overflow-x:auto"><table><thead><tr><th>Name</th><th class="num">Version</th><th>Saved</th><th>Comment</th><th>Datasets</th><th class="num">Rules</th><th><span class="sr">Actions</span></th></tr></thead><tbody>
      ${list.map(t => `<tr><td><a href="#/template/${encodeURIComponent(t.name)}"><b>${esc(t.name)}</b></a></td><td class="num">v${esc(t.version)}</td>
        <td class="small nowrap">${esc(t.savedBy || '')}<div class="muted">${esc(fmtTime(t.savedAt))}</div></td><td class="wrap small">${esc(t.comment || '')}</td>
        <td class="wrap">${(t.feeds || []).map(f => `<span class="chip">${esc(pretty(f.name || f.id))}${f.onDemand ? ' <span class="muted">on demand</span>' : ''}</span>`).join('')}</td>
        <td class="num">${fmtInt(t.rules || 0)}</td>
        <td class="nowrap"><a class="btn small" href="#/template/${encodeURIComponent(t.name)}?run=1" ${can('ANALYST') ? '' : 'hidden'}>Run…</a>
          <a class="btn small ghost" href="#/template/${encodeURIComponent(t.name)}">Open</a></td></tr>`).join('')}</tbody></table></div>`
      : `<div class="empty"><p>No templates yet.</p><p>Open a finished reconciliation and click <b>Save as template</b> (ADMIN role).</p></div>`}</div>`;
}

const PLACEHOLDER = /\{([A-Za-z_][\w]*)(?::[^}]*)?\}/g;
function placeholdersOf(refs) {
  const out = new Set();
  for (const r of refs) for (const m of String(r || '').matchAll(PLACEHOLDER)) out.add(m[1]);
  return [...out];
}
const isUploadId = r => /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(String(r || ''));

async function showTemplate(name, q) {
  const seq = renderSeq;
  app.innerHTML = '<div class="loading">Loading…</div>';
  let t, versions, rules;
  try {
    [t, versions, rules] = await Promise.all([api('/templates/' + encodeURIComponent(name) + qs({version: q.get('v') || null})),
      api('/templates/' + encodeURIComponent(name) + '/versions'), api('/templates/' + encodeURIComponent(name) + '/rules')]);
  } catch (e) { app.innerHTML = `<div class="panel">${esc(e.message)} <a href="#/templates">All templates</a></div>`; return; }
  if (seq !== renderSeq) return;
  const setup = t.setup || {feeds: [], links: []};
  app.innerHTML = `<nav class="crumbs" aria-label="Path"><a href="#/templates">Templates</a><span class="sep" aria-hidden="true">›</span><span class="cur" aria-current="page">${esc(t.name)}</span></nav>
    <div class="pagehead"><div><h1>${esc(t.name)} <span class="badge">v${esc(t.version)}</span></h1>
      <div class="sub">Saved by ${esc(t.savedBy || '')} ${esc(fmtTime(t.savedAt))}${t.comment ? ` · “${esc(t.comment)}”` : ''} · ${plural(setup.feeds.length, 'dataset')} · ${plural(setup.links.length, 'link')}</div></div>
      <div class="row" style="margin:0">${can('ADMIN') ? `<button type="button" class="btn danger" id="tpl-del">Delete template</button>` : ''}</div></div>
    <div class="grid-60">
      <section class="panel" aria-labelledby="h-run" id="runpanel"><h2 id="h-run">Run this template</h2><div id="runform"></div></section>
      <div>
        <section class="panel" aria-labelledby="h-ver"><h2 id="h-ver">Versions</h2>
          <table><thead><tr><th>Version</th><th>Saved</th><th>Comment</th><th class="num">Datasets</th></tr></thead><tbody>
          ${versions.map(v => `<tr class="${v.version === t.version ? 'sel' : ''}"><td><a href="#/template/${encodeURIComponent(name)}?v=${v.version}">v${esc(v.version)}</a>${v.version === versions[0].version ? ' <span class="muted small">latest</span>' : ''}</td>
            <td class="small nowrap">${esc(v.savedBy || '')} · ${esc(fmtTime(v.savedAt))}</td><td class="wrap small">${esc(v.comment || '')}</td><td class="num">${fmtInt(v.feeds)}</td></tr>`).join('')}</tbody></table></section>
        <section class="panel" aria-labelledby="h-set"><h2 id="h-set">Setup (v${esc(t.version)})</h2>
          ${lineageHtml({feeds: setup.feeds.map(f => ({id: f.id, name: f.config.name || f.id, keyColumns: f.config.keyColumns, status: f.onDemand ? 'ON_DEMAND' : '', onDemand: f.onDemand, summary: {}})),
            links: setup.links.map((l, i) => ({...l, id: l.id || 'l' + i}))}, {compact: true, static: true})}
          <table style="margin-top:10px"><thead><tr><th>Dataset</th><th>Key</th><th>Default sources (A / B)</th></tr></thead><tbody>
          ${setup.feeds.map(f => `<tr><td><b>${esc(f.config.name || f.id)}</b>${f.onDemand ? ' <span class="badge ON_DEMAND">ON DEMAND</span>' : ''}</td><td>${esc((f.config.keyColumns || []).join(' + '))}</td>
            <td class="small mono breakall">${[f.baseline, f.testrun].map(r => isUploadId(r) ? `<span title="${esc(r)}">uploaded file ${esc(r.slice(0, 8))}…</span>` : esc(r)).join('<br>')}</td></tr>`).join('')}</tbody></table></section>
      </div>
    </div>
    <section class="panel" aria-labelledby="h-rules"><div class="panel-h"><h2 id="h-rules">Explanation rules</h2>
      <span class="small muted">Applied to every new run of this template: matching differences are reviewed automatically (author “rule:…”), so only new differences stay unexplained.</span></div>
      <div id="rules"></div></section>`;
  requestAnimationFrame(() => drawLineageEdges({links: setup.links.map((l, i) => ({...l, id: l.id || 'l' + i}))}, app));
  if ($('#tpl-del')) $('#tpl-del').onclick = async () => {
    if (!await appConfirm(`Delete template "${name}" with all ${versions.length} versions and its rules? Runs made from it are kept.`, {title: 'Delete template', okText: 'Delete', danger: true})) return;
    try { await delApi('/templates/' + encodeURIComponent(name)); toast('Deleted template ' + name); location.hash = '#/templates'; } catch (e) { toast(e.message, true); }
  };
  renderRules(name, rules, setup);
  renderRunForm(name, t, versions);
  if (q.get('run')) $('#runpanel').scrollIntoView();
}

function ruleTargetTxt(tg) {
  if (!tg) return '';
  const f = tg.feed ? `<b>${esc(tg.feed)}</b> ` : '';
  if (tg.type === 'DRIVER') return `${f}cause <span class="mono">${esc(tg.driver)}</span>`;
  if (tg.type === 'CAUSE') return `${f}root cause <b>${esc(dispKey(tg.key))}</b>`;
  if (tg.type === 'ROW') return `${f}row <b>${esc(dispKey(tg.key))}</b>`;
  return `${f}whole dataset`;
}

/** Numeric columns of the template's feeds (for a hand rule's band). */
function measureOptions(setup) {
  const cols = new Set();
  for (const f of setup.feeds) for (const [n, c] of Object.entries((f.config && f.config.columns) || {})) if (c && c.type === 'NUMERIC' && c.rollup !== 'NONE') cols.add(n);
  const list = [...cols].sort((a, b) => measureRank(a) - measureRank(b));
  return list.length ? list.map(c => `<option>${esc(c)}</option>`).join('') : '<option value="">(type a column)</option>';
}
/** When a rule applies: reviewed values (and band), or a hand-made band, and its expiry. */
function ruleScopeTxt(r) {
  const p = [];
  const n = r.rows ? Object.keys(r.rows).length : 0;
  if (n) p.push(`same difference as reviewed on ${plural(n, 'row')}`);
  if (r.band && (r.band.abs != null || r.band.pct != null)) p.push(`within ${r.band.abs != null ? '± ' + fmtN(r.band.abs) : ''}${r.band.abs != null && r.band.pct != null ? ' or ' : ''}${r.band.pct != null ? '± ' + fmtN(r.band.pct) + ' %' : ''}`);
  if (r.measure) p.push(`${esc(r.measure)} change ${r.minDelta != null ? '≥ ' + fmtN(r.minDelta) : ''}${r.minDelta != null && r.maxDelta != null ? ' and ' : ''}${r.maxDelta != null ? '≤ ' + fmtN(r.maxDelta) : ''}`);
  if (!n && !r.measure) p.push('<span class="warnc">no reviewed values: matching rows are marked Open</span>');
  const exp = r.expires ? `<div class="${r.expires < new Date().toISOString().slice(0, 10) ? 'warnc' : 'muted'}">expires ${esc(r.expires)}</div>` : '';
  return p.join('; ') + exp;
}

function renderRules(name, rules, setup) {
  const el = $('#rules');
  el.innerHTML = `${rules.length ? `<div style="overflow-x:auto"><table><thead><tr><th>Target</th><th>Status</th><th>Applies when</th><th>Comment</th><th>Ticket</th><th>Created</th>${can('ADMIN') ? '<th><span class="sr">Actions</span></th>' : ''}</tr></thead><tbody>
    ${rules.map(r => `<tr><td class="wrap">${ruleTargetTxt(r.target)}</td><td>${annBadge({status: r.status})}</td><td class="wrap small">${ruleScopeTxt(r)}</td><td class="wrap">${esc(r.comment || '')}</td><td>${esc(r.ticket || '')}</td>
      <td class="small nowrap">${esc(r.author || '')} · ${esc(fmtTime(r.created))}${r.sourceJob ? `<div><a href="#/job/${esc(r.sourceJob)}">from run ${esc(r.sourceJob)}</a></div>` : ''}</td>
      ${can('ADMIN') ? `<td><button type="button" class="btn small danger" data-rdel="${esc(r.id)}">Delete</button></td>` : ''}</tr>`).join('')}</tbody></table></div>`
    : '<div class="empty">No rules yet. Review a cause or row in a run of this template and tick “Also save as a rule”, or add one here.</div>'}
    ${can('ADMIN') ? `<details style="margin-top:10px"><summary>Add a rule</summary><form id="rulef" class="row" style="margin-top:8px">
      <label class="f">Type<select id="rt"><option value="DRIVER">Cause (driver id)</option><option value="CAUSE">Root cause (key)</option><option value="ROW">Row (key)</option><option value="FEED">Whole dataset</option></select></label>
      <label class="f">Dataset<select id="rf">${setup.feeds.map(f => `<option value="${esc(f.id)}">${esc(f.config.name || f.id)}</option>`).join('')}</select></label>
      <label class="f" id="rk-w"><span id="rk-l">Driver id</span><input type="text" id="rk" placeholder="e.g. OWN:risk_weight_pct,rwa or REF:securities/SEC0005"></label>
      <label class="f">Status<select id="rs">${ANN_STATUSES.map(([k, l]) => `<option value="${k}">${l}</option>`).join('')}</select></label>
      <label class="f req" style="flex:1"><span>Comment</span><input type="text" id="rc"></label>
      <label class="f">Ticket<input type="text" id="rtk" size="12"></label>
      <label class="f req"><span>Measure</span><select id="rm">${measureOptions(setup)}</select></label>
      <label class="f"><span>Row change from</span><input type="number" step="any" id="rmin" size="10" placeholder="min"></label>
      <label class="f"><span>to</span><input type="number" step="any" id="rmax" size="10" placeholder="max"></label>
      <label class="f"><span>Expires</span><input type="date" id="rexp"></label>
      <button class="btn" type="submit">Add rule</button></form>
      <p class="small muted">A rule added here has no reviewed values, so it needs a band: it gives its status only to rows whose change in the
        measure lies between min and max (e.g. 0 to 5000). Other rows it targets are marked Open (“rule matched but the difference changed”).
        Rules saved from a review instead store the reviewed values. Multi-column keys: separate values with | (e.g. P003|EUR).</p></details>` : ''}`;
  $$('[data-rdel]', el).forEach(b => b.onclick = async () => {
    if (!await appConfirm('Delete this rule? Runs already reviewed by it keep their reviews.', {title: 'Delete rule', okText: 'Delete', danger: true})) return;
    try { await delApi(`/templates/${encodeURIComponent(name)}/rules/${encodeURIComponent(b.dataset.rdel)}`); renderRules(name, await api(`/templates/${encodeURIComponent(name)}/rules`), setup); }
    catch (e) { toast(e.message, true); }
  });
  const f = $('#rulef');
  if (!f) return;
  const sync = () => { const t = $('#rt').value; $('#rk-w').classList.toggle('hide', t === 'FEED'); $('#rk-l').textContent = t === 'DRIVER' ? 'Driver id' : 'Key'; };
  $('#rt').onchange = sync; sync();
  f.onsubmit = async e => {
    e.preventDefault();
    const type = $('#rt').value, k = $('#rk').value.trim(), comment = $('#rc').value.trim();
    if (!comment) { toast('A comment is required', true); $('#rc').focus(); return; }
    if (type !== 'FEED' && !k) { toast('Enter the ' + (type === 'DRIVER' ? 'driver id' : 'key'), true); return; }
    const target = {type, feed: $('#rf').value};
    if (type === 'DRIVER') target.driver = k; else if (type !== 'FEED') target.key = k.split('|').map(x => x.trim()).join(SEP);
    try {
      const mn = $('#rmin').value.trim(), mx = $('#rmax').value.trim();
      if (!mn && !mx) { toast('Give the band of the row change (min and/or max).', true); $('#rmin').focus(); return; }
      await postJson(`/templates/${encodeURIComponent(name)}/rules`, {target, status: $('#rs').value, comment, ticket: $('#rtk').value.trim() || null,
        measure: $('#rm').value, minDelta: mn ? +mn : null, maxDelta: mx ? +mx : null, expires: $('#rexp').value || null});
      toast('Rule added');
      renderRules(name, await api(`/templates/${encodeURIComponent(name)}/rules`), setup);
    } catch (err) { toast(err.message, true); }
  };
}

/** Run form: version, run name, parameters ({date} and any other placeholder), and per feed: keep default, upload or path. */
function renderRunForm(name, t, versions) {
  const el = $('#runform');
  if (!can('ANALYST')) { el.innerHTML = `<p class="muted">Running a template needs the ANALYST role (you are ${esc(ME.user)}).</p>`; return; }
  const setup = t.setup;
  const R = {version: t.version, name: '', params: {date: new Date().toISOString().slice(0, 10)}, sources: {}};
  for (const f of setup.feeds) R.sources[f.id] = {baseline: {mode: 'default', value: ''}, testrun: {mode: 'default', value: ''}};
  const refs = () => setup.feeds.flatMap(f => ['baseline', 'testrun'].map(s => R.sources[f.id][s].mode === 'default' ? f[s] : R.sources[f.id][s].mode === 'path' ? R.sources[f.id][s].value : ''));
  const draw = () => {
    const ph = placeholdersOf(refs()).filter(p => p !== 'date');
    for (const p of ph) if (R.params[p] == null) R.params[p] = '';
    el.innerHTML = `<div class="row">
        <label class="f">Version<select id="run-v">${versions.map(v => `<option value="${v.version}" ${v.version === R.version ? 'selected' : ''}>v${v.version}${v.version === versions[0].version ? ' (latest)' : ''}</option>`).join('')}</select></label>
        <label class="f" style="flex:1"><span>Run name (optional)</span><input type="text" id="run-n" value="${esc(R.name)}" placeholder="${esc(t.name)} ${esc(R.params.date)}"></label>
        <label class="f"><span>Date <span class="muted">{date}</span></span><input type="date" id="run-d" value="${esc(R.params.date)}"></label>
        ${ph.map(p => `<label class="f req"><span>${esc(p)} <span class="muted">{${esc(p)}}</span></span><input type="text" data-param="${esc(p)}" value="${esc(R.params[p] || '')}"></label>`).join('')}
      </div>
      <p class="small muted">For each file keep the template's source, upload a new file, or give a server / NAS path or <code>s3://bucket/key</code>.
        Placeholders: <code>{date}</code>, <code>{date:yyyyMMdd}</code> (any date pattern), <code>{anyParam}</code>.</p>
      <table class="runsrc"><thead><tr><th>Dataset</th><th>Baseline (A)</th><th>Test run (B)</th></tr></thead><tbody>
      ${setup.feeds.map(f => `<tr><td><b>${esc(f.config.name || f.id)}</b>${f.onDemand ? '<div class="small muted">on demand</div>' : ''}</td>
        ${['baseline', 'testrun'].map(s => { const S = R.sources[f.id][s]; const id = `src-${f.id}-${s}`;
          return `<td><div class="srcpick">
            <select data-f="${esc(f.id)}" data-s="${s}" data-k="mode" aria-label="${esc((f.config.name || f.id) + ' ' + s)} source">
              <option value="default" ${S.mode === 'default' ? 'selected' : ''}>Template default</option><option value="upload" ${S.mode === 'upload' ? 'selected' : ''}>Upload a file</option><option value="path" ${S.mode === 'path' ? 'selected' : ''}>Server path / S3</option></select>
            ${S.mode === 'default' ? `<div class="small mono muted breakall">${esc(isUploadId(f[s]) ? 'uploaded file ' + f[s].slice(0, 8) + '…' : f[s])}</div>` : ''}
            ${S.mode === 'path' ? `<input type="text" id="${id}" data-f="${esc(f.id)}" data-s="${s}" data-k="value" value="${esc(S.value)}" placeholder="e.g. s3://risk/{date:yyyyMMdd}/${esc(f.id)}.csv" aria-label="${esc(f.id + ' ' + s)} path">` : ''}
            ${S.mode === 'upload' ? `<input type="file" data-f="${esc(f.id)}" data-s="${s}" data-k="file" aria-label="${esc(f.id + ' ' + s)} file">${S.value ? `<div class="small better">✓ ${esc(S.fileName || 'uploaded')}</div>` : ''}` : ''}
          </div></td>`; }).join('')}</tr>`).join('')}</tbody></table>
      <div class="err small" id="run-err" role="alert"></div>
      <div class="row" style="margin-top:10px"><button type="button" class="btn" id="run-go">Run template</button>
        <span class="small muted">Template rules are applied when the run finishes.</span></div>`;
    $('#run-v').onchange = async e => {
      R.version = +e.target.value;
      try { const tv = await api('/templates/' + encodeURIComponent(name) + qs({version: R.version})); t.setup = tv.setup; } catch (err) { toast(err.message, true); }
      draw();
    };
    $('#run-n').oninput = e => R.name = e.target.value;
    $('#run-d').onchange = e => { R.params.date = e.target.value; };
    $$('[data-param]', el).forEach(i => i.oninput = () => R.params[i.dataset.param] = i.value);
    $$('[data-k]', el).forEach(i => {
      const S = R.sources[i.dataset.f][i.dataset.s];
      if (i.dataset.k === 'mode') i.onchange = () => { S.mode = i.value; S.value = ''; draw(); };
      else if (i.dataset.k === 'value') i.oninput = () => S.value = i.value;
      else i.onchange = async () => {
        const file = i.files[0];
        if (!file) return;
        const fd = new FormData();
        fd.append('file', file);
        const tt = toast('Uploading ' + file.name + '…');
        try { const p = await api('/uploads', {method: 'POST', body: fd}); S.value = p.uploadId; S.fileName = p.fileName; draw(); }
        catch (err) { toast('Upload failed: ' + err.message, true); } finally { tt.remove(); }
      };
    });
    $('#run-go').onclick = async () => {
      const body = {version: R.version, params: {}, sources: {}};
      if (R.name.trim()) body.name = R.name.trim();
      for (const [k, v] of Object.entries(R.params)) if (v !== '' && v != null) body.params[k] = v;
      for (const [fid, s] of Object.entries(R.sources)) for (const side of ['baseline', 'testrun']) {
        if (s[side].mode === 'default') continue;
        if (!s[side].value) { $('#run-err').textContent = `${fid} ${side}: ${s[side].mode === 'upload' ? 'upload a file' : 'enter a path'} or choose “Template default”.`; return; }
        (body.sources[fid] = body.sources[fid] || {})[side] = s[side].value;
      }
      const missing = placeholdersOf(refs()).filter(p => !body.params[p]);
      if (missing.length) { $('#run-err').textContent = 'Give a value for ' + missing.map(p => '{' + p + '}').join(', '); return; }
      $('#run-go').disabled = true;
      try {
        const j = await postJson(`/templates/${encodeURIComponent(name)}/run`, body);
        location.hash = '#/job/' + j.id;
      } catch (err) { $('#run-err').textContent = err.message; $('#run-go').disabled = false; }
    };
  };
  draw();
}

// ================================================================ audit trail
const AUDIT_TYPES = ['JOB_SUBMITTED', 'JOB_FINISHED', 'JOB_DELETED', 'ANNOTATION', 'SIGNOFF', 'RULE_SAVED', 'RULE_DELETED', 'RULE_APPLIED',
  'TEMPLATE_SAVED', 'TEMPLATE_DELETED', 'FEED_SAVED', 'FEED_DELETED', 'EXPORT'];

function auditSummary(e) {
  const d = e.details || {};
  switch (e.type) {
    case 'JOB_SUBMITTED': return `Submitted “${esc(d.name || '')}”${d.template ? ` from template ${esc(d.template)} v${esc(d.templateVersion)}` : ''} · app ${esc(d.appVersion || '')}`;
    case 'JOB_FINISHED': return `${esc(d.status || '')}${d.error ? ': ' + esc(d.error) : ''} · ${Object.entries(d.feeds || {}).map(([f, x]) => `${esc(f)} ${esc(x.status)}`).join(', ')}`;
    case 'JOB_DELETED': return `Deleted “${esc(d.name || '')}” (run by ${esc(d.runBy || '')})`;
    case 'ANNOTATION': return `${annBadge({status: d.status})} ${ruleTargetTxt(d.target)}${d.comment ? ' — “' + esc(d.comment) + '”' : ''}${d.ticket ? ' [' + esc(d.ticket) + ']' : ''}${d.ruleId ? ' · by rule' : ''}`;
    case 'SIGNOFF': return `${signoffBadge({state: d.decision})}${d.comment ? ' “' + esc(d.comment) + '”' : ''} · ${fmtInt(d.unexplained || 0)} unexplained · run by ${esc(d.runBy || '')}`;
    case 'RULE_SAVED': case 'RULE_DELETED': return `Template ${esc(d.template || '')}: ${d.rule ? ruleTargetTxt(d.rule.target) + ' ' + annBadge({status: d.rule.status}) : esc(JSON.stringify(d.rule || ''))}`;
    case 'RULE_APPLIED': return `Template ${esc(d.template || '')}: ${plural((d.applied || []).length, 'rule')} applied`;
    case 'TEMPLATE_SAVED': return `Template ${esc(d.template || '')} v${esc(d.version)}${d.fromJob ? ' from run ' + esc(d.fromJob) : ''}${d.comment ? ' — “' + esc(d.comment) + '”' : ''}`;
    case 'TEMPLATE_DELETED': return `Template ${esc(d.template || '')} (${esc(d.versions)} versions)`;
    case 'FEED_SAVED': case 'FEED_DELETED': return `Feed ${esc(typeof d.feed === 'string' ? d.feed : (d.feed && d.feed.name) || '')}`;
    case 'EXPORT': return `Excel export of ${esc(d.feed || '')}${d.scope && Object.keys(d.scope).length ? ' (scoped)' : ''}`;
    default: return esc(JSON.stringify(d).slice(0, 200));
  }
}

async function showAudit(q) {
  const seq = renderSeq;
  const f = {jobId: q.get('job') || '', type: q.get('type') || '', limit: +(q.get('limit') || 200)};
  app.innerHTML = `<div class="pagehead"><div><h1>Audit trail</h1><div class="sub">Append-only record of runs, input fingerprints, reviews, sign-offs, templates, rules and exports. Newest first.</div></div>
      <div class="row" style="margin:0"><a class="btn ghost" id="aud-csv" href="#">Download CSV</a></div></div>
    <div class="panel"><form class="filters" id="audf">
      <label class="f">Reconciliation id<input type="text" id="aud-j" value="${esc(f.jobId)}" size="10" placeholder="any"></label>
      <label class="f">Event type<select id="aud-t"><option value="">any</option>${AUDIT_TYPES.map(t => `<option ${t === f.type ? 'selected' : ''}>${t}</option>`).join('')}</select></label>
      <label class="f">Show<select id="aud-l">${[50, 200, 1000, 5000].map(n => `<option ${n === f.limit ? 'selected' : ''}>${n}</option>`).join('')}</select></label>
      <button class="btn" type="submit">Apply</button>
    </form><div id="aud"><div class="loading">Loading…</div></div></div>`;
  const apiQ = {jobId: f.jobId || null, type: f.type || null, limit: f.limit};
  $('#aud-csv').href = '/api/audit' + qs({...apiQ, format: 'csv'});
  $('#audf').onsubmit = e => {
    e.preventDefault();
    location.hash = '#/audit' + qs({job: $('#aud-j').value.trim(), type: $('#aud-t').value, limit: $('#aud-l').value !== '200' ? $('#aud-l').value : null});
  };
  let ev;
  try { ev = await api('/audit' + qs(apiQ)); } catch (e) { $('#aud').innerHTML = `<div class="empty">${esc(e.message)}</div>`; return; }
  if (seq !== renderSeq) return;
  $('#aud').innerHTML = ev.length ? `<div class="tablewrap" style="max-height:none"><table><thead><tr><th>When</th><th>Event</th><th>User</th><th>Reconciliation</th><th>Details</th><th>Server</th></tr></thead><tbody>
    ${ev.map((e, i) => `<tr><td class="nowrap small">${esc(fmtTime(e.at))}</td><td><span class="badge AUD">${esc(e.type)}</span></td><td>${esc(e.user || '')}</td>
      <td>${e.jobId ? `<a href="#/job/${esc(e.jobId)}" class="mono">${esc(e.jobId)}</a> <a href="#/audit?job=${esc(e.jobId)}" class="small" title="Only this run's events">filter</a>` : ''}</td>
      <td class="wrap">${auditSummary(e)} <button type="button" class="btn link small" data-raw="${i}" aria-expanded="false">details</button><pre class="raw hide" id="raw-${i}"></pre></td>
      <td class="small muted">${esc(e.node || '')}</td></tr>`).join('')}</tbody></table></div>
    <p class="small muted">${plural(ev.length, 'event')}${ev.length >= f.limit ? ' (limit reached: raise “Show” or filter)' : ''}.</p>`
    : '<div class="empty">No audit events match.</div>';
  $$('[data-raw]').forEach(b => b.onclick = () => {
    const pre = $('#raw-' + b.dataset.raw);
    if (!pre.textContent) pre.textContent = JSON.stringify(ev[+b.dataset.raw].details, null, 2);
    pre.classList.toggle('hide');
    b.setAttribute('aria-expanded', String(!pre.classList.contains('hide')));
  });
}
