const { invoke } = __TAURI__.core, { listen } = __TAURI__.event;
const $ = id => document.getElementById(id), show = (id, on) => $(id).toggleAttribute('hidden', !on);
const calm = matchMedia('(prefers-reduced-motion:reduce)').matches;
const ICON = { text: 'M5 7V5h14v2M12 5v14M9 19h6', image: 'M4 5h16v14H4zM4 16l5-5 4 4 3-3 4 4M15 9h.01', file: 'M6 3h8l4 4v14H6zM14 3v4h4' };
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

function render(n) {
  const first = !s; s = n;
  const on = s.link === 'connected', paired = s.link !== 'unpaired', live = on && !s.paused;
  show('unpaired', !paired && !s.settings); show('paired', paired && !s.settings); show('settings', s.settings);
  show('pause', on && !s.settings); show('gear', !s.settings); show('back', s.settings);
  $('h').textContent = s.settings ? 'Settings' : 'Twining';
  $('pause').setAttribute('aria-label', s.paused ? 'Resume sharing' : 'Pause sharing');
  $('pp').setAttribute('d', s.paused ? 'M5.5 3.5v9l7-4.5z' : 'M5.5 3.5v9M10.5 3.5v9');
  $('pp').style.cssText = s.paused ? 'fill:currentColor' : 'stroke-width:2.6';
  if (!paired) {
    show('qr', s.code);
    $('status').textContent = s.code ? 'Scan with Twining on your phone' : 'Getting ready…';
    if (s.code) {
      const { n: k, bits } = s.code; let d = '';
      for (let i = 0; i < bits.length; i++) if (bits[i] === '1') d += `M${i % k} ${Math.floor(i / k)}h1v1h-1z`;
      $('qr').innerHTML = `<svg viewBox="0 0 ${k} ${k}"><path d="${d}"/></svg>`;
    }
    $('uhint').textContent = s.notice ?? 'This code works once. Both devices need to be on the same Wi‑Fi.';
  } else {
    $('peer').textContent = s.peer;
    $('state').textContent = !on ? "Can't find your phone" : s.paused ? 'Paused' : 'Connected';
    const hint = s.notice ?? (!on ? 'Check both are on the same Wi‑Fi. Twining reconnects by itself.' : s.paused ? 'Nothing is being shared.' : '');
    $('hint').textContent = hint; show('hint', hint);
    const m = s.moving, l = s.last;
    show('item', m || l); show('bar', m); show('cancel', m); show('ok', !m && !s.place); show('show', !m && s.place);
    if (m) {
      $('ic').setAttribute('d', ICON.file); $('t').textContent = m.name;
      $('d').textContent = amount(m) + (m.rate > 0 ? `, ${mb(m.rate)}/s` : '');
      const p = m.done / Math.max(m.total, 1); $('fill').style.width = `${p * 100}%`; dot(m.outgoing ? p : 1 - p);
    } else {
      dot(bead);
      if (l) { $('ic').setAttribute('d', ICON[l.kind]); $('t').textContent = l.name; $('d').textContent = `${l.kind === 'text' ? '' : size(l.size) + ' · '}${s.place ? `In ${s.place}` : `${l.outgoing ? 'Sent' : 'Received'} ${ago(l.at)}`}`; }
    }
    show('large', s.large.length && live); show('drop', live);
    $('lt').textContent = s.large.length === 1 ? s.large[0] : `${s.large.length} files`;
    settle();
    if (!first && l && l.kind !== 'file' && l.at !== seen) travel(l.outgoing);
  }
  seen = s.last?.at;
  for (const k of ['copy', 'login', 'updates']) $(k).setAttribute('aria-checked', s[k]);
  $('folder').textContent = s.folder; show('reset', s.custom);
  const u = s.update, ready = u.state === 'ready';
  $('version').textContent = `Version ${s.version}`;
  $('ustate').textContent = { idle: '', checking: 'Checking…', current: 'Up to date', ready: `Version ${u.detail} is ready`, failed: u.detail }[u.state];
  show('update', ready); show('check', !ready); $('check').disabled = u.state === 'checking';
  show('end', paired); $('end').textContent = sure ? 'Click again to unpair' : `Unpair ${s.peer}`;
  $('end').classList.toggle('sure', !!sure);
}

$('pause').onclick = () => invoke('pause', { on: !s.paused });
$('cancel').onclick = () => invoke('cancel');
$('send').onclick = () => invoke('send_large');
for (const k of ['copy', 'login', 'updates']) $(k).onclick = () => invoke(k, { on: !s[k] });
for (const [id, cmd] of Object.entries({ choose: 'choose_folder', reset: 'default_folder', show: 'show_file', check: 'check_update', update: 'install_update', quit: 'quit' })) $(id).onclick = () => invoke(cmd);
$('gear').onclick = () => invoke('settings', { on: true });
$('back').onclick = () => invoke('settings', { on: false });
$('end').onclick = () => {
  if (sure) { clearTimeout(sure); sure = 0; invoke('settings', { on: false }); return invoke('unpair'); }
  sure = setTimeout(() => { sure = 0; render(s); }, 3000); render(s);
};
addEventListener('keydown', e => { if (e.key === 'Escape') invoke('hide'); });
addEventListener('contextmenu', e => e.preventDefault());
setInterval(() => s && render(s), 30000);
new ResizeObserver(() => invoke('fit', { height: $('m').offsetHeight })).observe($('m'));
listen('state', e => render(e.payload));
listen('over', e => document.body.classList.toggle('over', e.payload && s?.link === 'connected' && !s.paused));
invoke('view').then(render);
