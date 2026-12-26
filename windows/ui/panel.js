const { invoke } = __TAURI__.core, { listen } = __TAURI__.event;
const $ = id => document.getElementById(id), show = (id, on) => $(id).toggleAttribute('hidden', !on);
const calm = matchMedia('(prefers-reduced-motion:reduce)').matches;
const ICON = { text: 'M5 7V5h14v2M12 5v14M9 19h6', image: 'M4 5h16v14H4zM4 16l5-5 4 4 3-3 4 4M15 9h.01', file: 'M6 3h8l4 4v14H6zM14 3v4h4' };
// Drawn on a 24 by 24 grid.
const DEV = {
  laptop: 'M5 5h14v10H5zM2.5 19h19', desktop: 'M3 4h18v12H3zM9 20h6M12 16v4', phone: 'M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3zM11 18h2',
  tablet: 'M6 3h12a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 18 21H6a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 6 3zM10.5 18h3', home: 'M4 11l8-7 8 7v9h-5.5v-6h-5v6H4z', work: 'M3.5 8h17v11.5h-17zM9 8V5h6v3M3.5 13h17',
  game: 'M7.5 8h9a4.5 4.5 0 0 1 4.3 5.8l-.9 3a2.2 2.2 0 0 1-3.8.8L14.5 16h-5l-1.6 1.6a2.2 2.2 0 0 1-3.8-.8l-.9-3A4.5 4.5 0 0 1 7.5 8zM8.5 10.5v3M7 12h3M15.5 12h.01', music: 'M9 18V5.5l10-2V16M9 18a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0M19 16a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0',
  heart: 'M12 20C5 15.5 3.5 12 3.5 9A4.3 4.3 0 0 1 12 7.5A4.3 4.3 0 0 1 20.5 9C20.5 12 19 15.5 12 20z', star: 'M12 3.5l2.6 5.4 5.9.8-4.3 4.1 1 5.9L12 16.9l-5.2 2.8 1-5.9L3.5 9.7l5.9-.8z', leaf: 'M5 19C4 10 9 4.5 20 4.5C20.5 15 15 20 7.5 17M5 20c1.5-5 4.5-8 9-10', bolt: 'M13 3L5 13.5h6L10.5 21 19 10.5h-6z',
};
const NAMES = { game: 'Game controller', work: 'Briefcase', leaf: 'Leaf' };
const TICK = '<u><svg viewBox="0 0 18 18"><path d="M3 9.5l4 4 8-9"/></svg></u>';
const el = (tag, cls, html = '') => Object.assign(document.createElement(tag), { className: cls, innerHTML: html });
const go = (at, id) => invoke('go', { screen: id ? { at, id } : { at } });
let picked = 0, ticks = new Set(), typing = 0, editing = '';
let s, sure = 0, twist = null, gap = null, bead = null, seen, spin = 0;

const mb = n => n < 1e9 ? `${Math.round(n / 1e6)} MB` : `${(n / 1e9).toFixed(1)} GB`;
const size = n => n < 1000 ? `${n} B` : n < 1e6 ? `${Math.round(n / 1e3)} KB` : n < 1e9 ? `${(n / 1e6).toFixed(1)} MB` : `${(n / 1e9).toFixed(2)} GB`;
const amount = m => { const a = mb(m.done), b = mb(m.total); return a.slice(-2) === b.slice(-2) ? `${a.slice(0, -3)} of ${b}` : `${a} of ${b}`; };
const ago = at => {
  const m = Math.floor((Date.now() - at) / 6e4), f = new Intl.RelativeTimeFormat('en', { numeric: 'auto' });
  return m < 1 ? 'just now' : m < 60 ? f.format(-m, 'minute') : m < 1440 ? f.format(-Math.floor(m / 60), 'hour') : f.format(-Math.floor(m / 1440), 'day');
};

function strands() {
  const W = 276, line = (sign, a, b) => {
    let d = '';
    for (let i = 0; i <= 60; i++) {
      const t = a + (b - a) * i / 60, o = sign * 17 * (twist * Math.sin(4 * Math.PI * t) + (1 - twist) * .55 * Math.sin(Math.PI * t));
      d += `${i ? 'L' : 'M'}${(6 + W * t).toFixed(1)} ${(28 + o).toFixed(1)}`;
    }
    return d;
  };
  const cut = .5 - .16 * gap, parts = gap > .02 ? [[0, cut], [1 - cut, 1]] : [[0, 1]];
  let h = '';
  for (const [sign, c] of [[1, 'pc'], [-1, 'phone']]) for (const [a, b] of parts) h += `<path stroke="var(--${c})" d="${line(sign, a, b)}"/>`;
  if (gap < .02) for (const i of [1, 3]) h += `<path stroke="var(--pc)" opacity="${twist}" d="${line(1, (i - .3) / 4, (i + .3) / 4)}"/>`;
  $('g').innerHTML = h;
}

function settle() {
  cancelAnimationFrame(spin);
  const step = () => {
    const a = s.link === 'connected' && !s.paused ? 1 : 0, b = s.link === 'connected' ? 0 : 1;
    if (twist === null || calm) { twist = a; gap = b; }
    twist += (a - twist) * .16; gap += (b - gap) * .16;
    const still = Math.abs(a - twist) + Math.abs(b - gap) < .004;
    if (still) { twist = a; gap = b; }
    strands();
    if (!still) spin = requestAnimationFrame(step);
  };
  step();
}

function dot(p) { $('bead').toggleAttribute('hidden', p === null); if (p !== null) $('bead').setAttribute('cx', 6 + 276 * p); }

function travel(out) {
  if (calm) return;
  const t0 = performance.now();
  const step = now => {
    const k = Math.min(1, (now - t0) / 800), e = 1 - (1 - k) ** 3;
    bead = k < 1 ? (out ? e : 1 - e) : null;
    if (!s.moving) dot(bead);
    if (k < 1) requestAnimationFrame(step);
  };
  requestAnimationFrame(step);
}

const glyph = i => `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="${DEV[i] ?? DEV.phone}"/></svg>`;

function row(d, detail, extra = '') {
  const b = el('button', 'dev', glyph(d.icon) + '<div class="t"></div>' + (extra || '<div class="d"></div>'));
  b.children[1].textContent = d.name;
  if (!extra) b.children[2].textContent = detail;
  return b;
}

/** Rebuilds a list only when it changed, so a click or the focus isn't lost to an update. */
function fill(id, items, make) {
  const k = JSON.stringify(items), box = $(id);
  if (box.dataset.k === k) return;
  const at = [...box.children].indexOf(document.activeElement);
  box.dataset.k = k;
  box.replaceChildren(...items.map(make));
  if (at >= 0) box.children[at]?.focus();
}

const status = d => d.link !== 'connected' ? 'Away' : d.paused ? 'Paused' : 'Connected';

function adding() {
  const p = s.pairing, asking = p.state === 'compare' || p.state === 'waiting', busy = p.state === 'connecting';
  show('scan', !asking); show('match', asking);
  if (asking) {
    if (p.digits) $('digits').textContent = `${p.digits.slice(0, 3)} ${p.digits.slice(3)}`;
    $('ask').textContent = p.state === 'compare' ? `Do this PC and ${p.name} show the same number?` : `Now press “They match” on ${p.name}`;
    $('ask').className = 'hint'; $('ask').style.cssText = 'font-size:14px;margin-top:12px;color:inherit;font-weight:600';
    $('mhint').textContent = p.state === 'compare' ? 'If the numbers differ, someone else may be in between.' : 'It pairs as soon as both have agreed.';
    show('yes', p.state === 'compare'); $('no').textContent = p.state === 'compare' ? 'They don’t' : 'Cancel'; $('no').style.gridColumn = p.state === 'compare' ? '' : '1 / 3';
    return;
  }
  show('qr', s.code);
  $('status').textContent = s.code ? 'Scan with Twining on your phone' : 'Getting ready…';
  if (s.code && $('qr').dataset.k !== s.code.bits) {
    const { n: k, bits } = s.code; let d = '';
    for (let i = 0; i < bits.length; i++) if (bits[i] === '1') d += `M${i % k} ${Math.floor(i / k)}h1v1h-1z`;
    $('qr').dataset.k = bits;
    $('qr').innerHTML = `<svg viewBox="0 0 ${k} ${k}"><path d="${d}"/></svg>`;
  }
  $('uhint').textContent = s.notice ?? 'Both devices need to be on the same Wi‑Fi.';
  show('none', !s.nearby.length);
  show('near', s.nearby.length);
  fill('near', s.nearby.map(d => ({ ...d, busy })), d => {
    const b = row({ name: d.name, icon: 'desktop' }, d.ready ? 'Pair' : 'Needs Twining 1.3');
    b.disabled = !d.ready || d.busy;
    b.onclick = () => invoke('pair_nearby', { key: d.key });
    return b;
  });
  const failed = p.state === 'failed';
  $('own').textContent = busy ? 'Connecting…' : failed ? p.why : s.address ? `This PC’s address is ${s.address}` : '';
  $('own').classList.toggle('warn', failed);
}

function moves(many) {
  const ids = s.moving.map(m => m.id);
  fill('moves', ids, id => {
    const c = el('div', 'card', `<span class="pic"><svg viewBox="0 0 24 24"><path d="${ICON.file}"/></svg></span><div><div class="t"></div><div class="d"></div><div class="bar"><i></i></div></div><button class="round" aria-label="Cancel transfer"><svg viewBox="0 0 16 16"><path d="M4 4l8 8M12 4l-8 8"/></svg></button>`);
    c.lastChild.onclick = () => invoke('cancel', { id });
    return c;
  });
  s.moving.forEach((m, i) => {
    const c = $('moves').children[i], who = s.devices.find(d => d.id === m.device)?.name;
    c.querySelector('.t').textContent = m.name;
    c.querySelector('.d').textContent = many ? `${m.outgoing ? 'To' : 'From'} ${who} · ${Math.floor(m.done / Math.max(m.total, 1) * 100)}%` : amount(m) + (m.rate > 0 ? `, ${mb(m.rate)}/s` : '');
    c.querySelector('i').style.width = `${m.done / Math.max(m.total, 1) * 100}%`;
  });
}

function picking() {
  const p = s.pick;
  show('pick', p);
  if (!p) return;
  const on = s.devices.some(d => d.link === 'connected' && !d.paused), can = d => !d.paused && (!on || d.link === 'connected');
  const able = s.devices.filter(can);
  if (picked !== p.key) { picked = p.key; ticks = new Set(able.length === 1 ? [able[0].id] : p.last); }
  const chosen = able.filter(d => ticks.has(d.id)).map(d => d.id);
  $('pt').textContent = p.choose ? `Send ${p.name} to` : p.name;
  $('pd').textContent = p.large ? 'Large, so not sent yet' : ''; show('pd', p.large);
  show('to', p.choose);
  fill('to', s.devices.map(d => ({ id: d.id, name: d.name, icon: d.icon, off: !can(d), state: status(d), on: chosen.includes(d.id) })), d => {
    const b = row(d, '', d.off || d.state === 'Away' ? `<div class="d">${d.state}</div>` : TICK);
    if (!d.off && d.state === 'Away') b.lastChild.outerHTML = TICK;
    b.setAttribute('role', 'checkbox'); b.setAttribute('aria-checked', d.on); b.disabled = d.off;
    b.onclick = () => { ticks.has(d.id) ? ticks.delete(d.id) : ticks.add(d.id); render(s); };
    return b;
  });
  $('send').disabled = p.choose && !chosen.length;
  $('send').onclick = () => invoke('send_pick', { to: chosen });
}

function edit(d, mine) {
  const key = mine ? 'me' : d.id;
  if (editing !== key || document.activeElement !== $('name') && !typing) $('name').value = d.name;
  editing = key;
  $('ehint').textContent = mine ? 'Your other devices see this name and icon.' : 'Only changes how it looks on this PC.';
  const save = (name, icon) => mine ? invoke('set_me', { name, icon }) : invoke('set_label', { id: d.id, name, icon });
  fill('icons', Object.keys(DEV).map(i => ({ i, on: i === d.icon, key })), ({ i, on }) => {
    const b = el('button', '', glyph(i));
    b.setAttribute('role', 'radio'); b.setAttribute('aria-checked', on);
    b.setAttribute('aria-label', NAMES[i] ?? i[0].toUpperCase() + i.slice(1));
    b.onclick = () => save($('name').value, i);
    return b;
  });
  $('name').oninput = () => { clearTimeout(typing); typing = setTimeout(() => { typing = 0; save($('name').value, d.icon); }, 500); };
  $('name').onkeydown = e => { if (e.key === 'Enter') $('name').blur(); };
  $('name').onblur = () => { if (typing) { clearTimeout(typing); typing = 0; save($('name').value, d.icon); } };
  show('ef', !mine);
  $('end').textContent = sure ? 'Click again to unpair' : `Unpair ${d.name}`;
  $('end').classList.toggle('sure', !!sure);
  $('end').onclick = () => {
    if (sure) { clearTimeout(sure); sure = 0; return invoke('unpair', { id: d.id }); }
    sure = setTimeout(() => { sure = 0; render(s); }, 3000); render(s);
  };
}

function render(n) {
  const first = !s, was = s && s.screen.at + s.screen.id; s = n;
  if (was !== s.screen.at + s.screen.id) { clearTimeout(sure); sure = 0; }
  const ds = s.devices, many = ds.length > 1, up = ds.filter(d => d.link === 'connected');
  const on = up.length > 0, paired = ds.length > 0, live = on && !s.paused;
  const at = s.screen.at === 'main' && !paired ? 'add' : s.screen.at, main = at === 'main', dev = ds.find(d => d.id === s.screen.id);
  show('add', at === 'add'); show('paired', main); show('settings', at === 'settings'); show('edit', at === 'me' || at === 'device');
  const back = !main && !(at === 'add' && !paired);
  show('pause', on && main); show('gear', !back); show('back', back);
  $('h').textContent = { main: 'Twining', add: paired ? 'Add a device' : 'Twining', settings: 'Settings', me: 'This PC', device: dev?.name }[at];
  $('pause').setAttribute('aria-label', s.paused ? 'Resume sharing' : 'Pause sharing');
  $('pp').setAttribute('d', s.paused ? 'M5.5 3.5v9l7-4.5z' : 'M5.5 3.5v9M10.5 3.5v9');
  $('pp').style.cssText = s.paused ? 'fill:currentColor' : 'stroke-width:2.6';
  if (at === 'add') adding();
  if (at === 'me') edit(s.me, true);
  if (at === 'device' && dev) edit(dev, false);
  if (paired) {
    $('peer').textContent = many ? `${ds.length} devices` : ds[0].name;
    const theirs = !many && ds[0].paused && on;
    $('state').textContent = !on ? many ? "Can't find your devices" : `Can't find ${ds[0].icon === 'phone' ? 'your phone' : ds[0].name}` : s.paused ? 'Paused' : theirs ? `Paused on ${ds[0].name}` : many && up.length < ds.length ? `Connected to ${up.length} of ${ds.length}` : 'Connected';
    const hint = s.notice ?? (!on ? 'Check they are on the same Wi‑Fi. Twining reconnects by itself.' : s.paused || theirs ? 'Nothing is being shared.' : '');
    $('hint').textContent = hint; show('hint', hint);
    show('devs', many);
    fill('devs', many ? ds : [], d => {
      const b = row(d, status(d));
      b.classList.toggle('away', d.link !== 'connected');
      b.onclick = () => go('device', d.id);
      return b;
    });
    moves(many);
    picking();
    const m = s.moving[0], l = s.last;
    show('item', !m && l); show('ok', !s.place); show('show', s.place);
    if (m) { const p = m.done / Math.max(m.total, 1); dot(m.outgoing ? p : 1 - p); } else dot(bead);
    if (l) { $('ic').setAttribute('d', ICON[l.kind]); $('t').textContent = l.name; $('d').textContent = `${l.kind === 'text' ? '' : size(l.size) + ' · '}${s.place ? `In ${s.place}` : `${l.outgoing ? 'Sent' : 'Received'} ${ago(l.at)}`}`; }
    show('drop', !s.pick && !s.paused && (on || many));
    settle();
    if (!first && l && l.kind !== 'file' && l.at !== seen) travel(l.outgoing);
  }
  seen = s.last?.at;
  if (at === 'settings') fill('all', [{ ...s.me, me: 1 }, ...ds, { add: 1 }], d => {
    if (d.add) {
      const b = el('button', 'dev', '<svg viewBox="0 0 24 24"><path d="M12 5v14M5 12h14"/></svg><div class="t">Add a device</div><div></div>');
      b.onclick = () => go('add');
      return b;
    }
    const b = row(d, d.me ? 'This PC' : status(d));
    b.onclick = () => d.me ? go('me') : go('device', d.id);
    return b;
  });
  for (const k of ['copy', 'login', 'updates']) $(k).setAttribute('aria-checked', s[k]);
  $('folder').textContent = s.folder; show('reset', s.custom);
  const u = s.update, ready = u.state === 'ready';
  $('version').textContent = `Version ${s.version}`;
  $('ustate').textContent = { idle: '', checking: 'Checking…', current: 'Up to date', ready: `Version ${u.detail} is ready`, failed: u.detail }[u.state];
  show('update', ready); show('check', !ready); $('check').disabled = u.state === 'checking';
}

$('pause').onclick = () => invoke('pause', { on: !s.paused });
$('drop_pick').onclick = () => invoke('drop_pick');
$('yes').onclick = () => invoke('agree');
$('no').onclick = () => invoke('refuse');
$('dial').onsubmit = e => { e.preventDefault(); invoke('pair_address', { address: $('address').value }); };
for (const k of ['copy', 'login', 'updates']) $(k).onclick = () => invoke(k, { on: !s[k] });
for (const [id, cmd] of Object.entries({ choose: 'choose_folder', reset: 'default_folder', show: 'show_file', check: 'check_update', update: 'install_update', quit: 'quit' })) $(id).onclick = () => invoke(cmd);
$('gear').onclick = () => go('settings');
$('back').onclick = () => { $('name').blur(); go(s.screen.at === 'settings' ? 'main' : 'settings'); };
addEventListener('keydown', e => { if (e.key === 'Escape') invoke('hide'); });
addEventListener('contextmenu', e => e.preventDefault());
setInterval(() => s && render(s), 30000);
new ResizeObserver(() => invoke('fit', { height: $('m').offsetHeight })).observe($('m'));
listen('state', e => render(e.payload));
listen('over', e => document.body.classList.toggle('over', e.payload && !s?.paused && (s?.link === 'connected' || s?.devices.length > 1)));
invoke('view').then(render);
