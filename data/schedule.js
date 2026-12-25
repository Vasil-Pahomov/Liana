// The schedule page: the day as a strip that borders cut into intervals (GET and POST /api/schedule, see src/api.h).
// The day is a circle: an interval lasts to the start of the next one, the last one goes over midnight to the first
// and is drawn as two pieces. So there are no borders (one interval, the whole day) or two and more: the first two
// come together, and so do the last two go. The unit gets the changes with the "Apply" button.

const DAY = 1440;
const STEP = 5;               // a border is dragged in steps of so many minutes
const BAR = 92;               // height of the strip, px, as in s.css
const KNOB = 52;              // the knobs of the borders are at least this far apart, px

let rows = [];                // the intervals ordered by `from`, fields as in the JSON
let max = 5;                  // how many there can be
let sel = 0;                  // the interval in the editor
let lists = null;             // {fx, pals}: what can be chosen, [{id, mask bit, button}], see addList()
let now = -1, nowAt = 0;      // the time on the unit in minutes and when it said so, Date.now()
let dirty = false;            // there are changes the unit has not got
let wrong = null;             // id of the time field with a time the border cannot have

function byId(id) { return document.getElementById(id); }
function wrap(m) { return (m + DAY) % DAY; }

// --- the model ---

function endOf(i) { return rows[(i + 1) % rows.length].from; }
function lengthOf(i) { return rows.length < 2 ? DAY : wrap(endOf(i) - rows[i].from); }
function spanOf(i) { return rows.length < 2 ? tr('All day', 'Весь день') : clock(rows[i].from) + ' – ' + clock(endOf(i)); }
function minuteNow() { return now < 0 ? -1 : Math.floor(now + (Date.now() - nowAt) / 60000) % DAY; }
function indexAt(m) {
	let i = rows.length - 1;
	while (i > 0 && rows[i].from > m) i--;
	return rows[i].from <= m ? i : rows.length - 1;
}
// whether border k can be at minute m: between its neighbours, which may be over midnight. Of two borders each
// may be anywhere but at the other one.
function fits(k, m) {
	const before = rows[(k + rows.length - 1) % rows.length].from;
	const room = wrap(endOf(k) - before) || DAY;
	const at = wrap(m - before);
	return at > 0 && at < room;
}
// a border may go over midnight, then the interval it starts is not at the same place in the list any more
function moveBorder(k, m) {
	const shown = rows[sel];
	rows[k].from = m;
	rows.sort(function(a, b) { return a.from - b.from; });
	sel = rows.indexOf(shown);
	changed();
}
function addBorder() {
	const cur = rows[sel];
	if (rows.length < 2) {
		rows = [Object.assign({}, cur, {from: 6 * 60}), Object.assign({}, cur, {from: 21 * 60})];
		sel = 1;
	} else {
		// the middle of the interval, on a quarter of an hour if there is one inside
		const length = lengthOf(sel);
		let m = wrap(Math.round((cur.from + length / 2) / 15) * 15);
		if (wrap(m - cur.from) === 0 || wrap(m - cur.from) >= length) m = wrap(cur.from + Math.floor(length / 2));
		const added = Object.assign({}, cur, {from: m});
		rows.push(added);
		rows.sort(function(a, b) { return a.from - b.from; });
		sel = rows.indexOf(added);
	}
	changed();
}
// the interval in the editor grows over its neighbour: the one before it (its start goes) or the one after it
function dropBorder(start) {
	const cur = rows[sel];
	const other = rows[(sel + (start ? rows.length - 1 : 1)) % rows.length];
	if (rows.length === 2) cur.from = 0;
	else if (start) cur.from = other.from;
	rows.splice(rows.indexOf(other), 1);
	rows.sort(function(a, b) { return a.from - b.from; });
	sel = rows.indexOf(cur);
	changed();
}
function changed() {
	dirty = true;
	wrong = null;
	say('');
	render();
}

// --- the strip ---

// as many elements in the box as asked for; they are kept, as one may be under the finger or have the focus
function pool(box, count, make) {
	while (box.children.length > count) box.removeChild(box.lastChild);
	while (box.children.length < count) box.appendChild(make(box.children.length));
	return box.children;
}
function make(tag, className, text) {
	const el = document.createElement(tag);
	if (tag === 'button') el.type = 'button';
	el.className = className;
	if (text !== undefined) el.textContent = text;
	return el;
}

function renderDay() {
	const width = byId('day').clientWidth;
	const px = function(m) { return m * width / DAY; };
	const n = rows.length;
	const minute = minuteNow();
	const current = minute < 0 ? -1 : indexAt(minute);

	const pieces = rows.map(function(row, i) { return {i: i, from: n > 1 ? row.from : 0, to: i < n - 1 ? rows[i + 1].from : DAY}; });
	if (n > 1 && rows[0].from > 0) pieces.unshift({i: n - 1, from: 0, to: rows[0].from});
	const segs = pool(byId('segs'), pieces.length, function() {
		const el = make('button', 'seg');
		el.appendChild(make('i', ''));
		el.appendChild(make('span', ''));
		el.addEventListener('click', function() { show(Number(el.dataset.i)); });
		return el;
	});
	pieces.forEach(function(p, k) {
		const row = rows[p.i], el = segs[k], w = px(p.to - p.from);
		el.dataset.i = p.i;
		el.className = 'seg' + (row.on ? '' : ' off') + (p.i === sel ? ' sel' : '');
		el.style.left = px(p.from) + 'px';
		el.style.width = w + 'px';
		el.setAttribute('aria-pressed', p.i === sel);
		el.setAttribute('aria-label', spanOf(p.i) + ', ' + about(row));
		el.firstChild.style.height = (row.on ? Math.max(3, Math.round(row.brightness * BAR / 255)) : 0) + 'px';
		el.lastChild.textContent = w < (row.on ? 30 : 42) ? '' : row.on ? row.brightness : tr('off', 'выкл');
		// aside of the line of the current time
		const line = px(minute - p.from);
		el.lastChild.style.left = (minute < p.from || Math.abs(line - w / 2) > 20 ? w / 2
			: Math.max(16, Math.min(w - 16, line + (line < w / 2 ? 20 : -20)))) + 'px';
	});

	byId('nowLine').style.display = minute < 0 ? 'none' : '';
	byId('nowLine').style.left = px(minute) - 1 + 'px';
	const label = byId('now');
	label.textContent = minute < 0 ? tr('The time is not known yet: the longest interval with the garland on counts',
		'Время ещё неизвестно: действует самый длинный интервал с включённой гирляндой') : tr('now ', 'сейчас ') + clock(minute);
	label.className = minute < 0 ? 'unknown' : '';
	label.style.left = minute < 0 ? 0 : Math.max(0, Math.min(width - 110, px(minute) - 55)) + 'px';

	// The knobs stand under their borders, aside when they would overlap: the mean of the layout pushed to the
	// right and the one pushed to the left
	const at = n > 1 ? rows.map(function(row) { return px(row.from); }) : [];
	const lo = KNOB / 2, hi = width - KNOB / 2, last = at.length - 1;
	const right = at.slice(), left = at.slice();
	const push = function(a) { for (let i = 0; i <= last; i++) a[i] = Math.max(a[i], i ? a[i - 1] + KNOB : lo); };
	const pull = function(a) { for (let i = last; i >= 0; i--) a[i] = Math.min(a[i], i < last ? a[i + 1] - KNOB : hi); };
	push(right); pull(right); pull(left); push(left);
	const knobs = pool(byId('knobs'), at.length, makeKnob);
	for (let k = 0; k <= last; k++) {
		const el = knobs[k], x = (right[k] + left[k]) / 2, d = at[k] - x;
		el.className = 'knob' + (k === sel || k === (sel + 1) % n ? ' sel' : '');
		el.style.left = x + 'px';
		el.lastChild.textContent = clock(rows[k].from);
		el.firstChild.style.height = Math.hypot(d, 16) + 'px';
		el.firstChild.style.transform = 'rotate(' + Math.atan2(d, 16) + 'rad)';
		el.setAttribute('aria-valuenow', rows[k].from);
		el.setAttribute('aria-valuetext', clock(rows[k].from));
	}
	byId('day').style.height = (at.length ? 192 : 134) + 'px';
	return current;
}

// by a finger or a key a border moves along the strip only: neither past its neighbours nor over midnight
function slide(k, m) {
	const lo = k > 0 ? Math.floor(rows[k - 1].from / STEP) * STEP + STEP : 0;
	const hi = (k < rows.length - 1 ? Math.ceil(rows[k + 1].from / STEP) * STEP : DAY) - STEP;
	if (lo > hi) return;
	const to = Math.max(lo, Math.min(hi, Math.round(m / STEP) * STEP));
	if (to !== rows[k].from) moveBorder(k, to);
}
// the editor shows an interval next to the border
function showAt(k) { if (sel !== k && (sel + 1) % rows.length !== k) show(k); }

function makeKnob(k) {
	const el = make('button', '');
	el.appendChild(make('i', ''));
	el.appendChild(make('span', ''));
	el.setAttribute('role', 'slider');
	el.setAttribute('aria-label', tr('Time', 'Момент'));
	el.setAttribute('aria-valuemin', 0);
	el.setAttribute('aria-valuemax', DAY - 1);
	let grabbed = null;
	el.addEventListener('pointerdown', function(e) {
		if (grabbed !== null || e.button) return;
		grabbed = {id: e.pointerId, x: e.clientX, from: rows[k].from, moved: false};
		try { el.setPointerCapture(e.pointerId); } catch (err) { /* the pointer is gone already */ }
		el.focus({preventScroll: true}); // a finger does not take the focus off a time field, see showTime()
		showAt(k);
	});
	el.addEventListener('pointermove', function(e) {
		if (grabbed === null || e.pointerId !== grabbed.id) return;
		const d = e.clientX - grabbed.x;
		if (Math.abs(d) > 3) grabbed.moved = true; // a tap is not a move
		if (grabbed.moved) slide(k, grabbed.from + d * DAY / byId('day').clientWidth);
	});
	['pointerup', 'pointercancel', 'lostpointercapture'].forEach(function(name) {
		el.addEventListener(name, function(e) { if (grabbed !== null && e.pointerId === grabbed.id) grabbed = null; });
	});
	el.addEventListener('keydown', function(e) {
		const d = {ArrowLeft: -STEP, ArrowDown: -STEP, ArrowRight: STEP, ArrowUp: STEP}[e.key];
		if (!d) return;
		e.preventDefault();
		showAt(k);
		slide(k, rows[k].from + d);
	});
	return el;
}

// --- the editor of an interval ---

// The start (0) and the end (1) of the interval are fields of type "time", for the popup of the phone. The browser
// writes the time in them by its own language, with AM and PM in some, so that text is hidden (see s.css) and there
// is another one over it, always of 24 hours.
function addTime(end) {
	const field = byId('t' + end);
	field.addEventListener('change', function() {
		const t = /^(\d+):(\d+)/.exec(field.value);
		const k = (sel + end) % rows.length;
		const m = t ? t[1] * 60 + Number(t[2]) : -1;
		if (m !== rows[k].from && m >= 0 && fits(k, m)) { moveBorder(k, m); return; }
		wrong = m === rows[k].from ? null : field.id;
		render();
	});
	// a time that does not fit gives way to the one of the border
	field.addEventListener('blur', function() { wrong = null; window.setTimeout(render, 0); });
}
function showTime(end, minute) {
	const field = byId('t' + end), bad = wrong === field.id;
	field.className = bad ? 'wrong' : '';
	// not under the fingers of the one who types
	if (field !== document.activeElement) field.value = clock(minute).padStart(5, '0');
	byId('v' + end).textContent = bad ? field.value || '--:--' : clock(minute);
}

function show(i) {
	sel = (i + rows.length) % rows.length;
	wrong = null;
	render();
}

function about(row) { return row.on ? tr('brightness ', 'яркость ') + row.brightness : tr('off', 'выкл'); }

function chosen(list, row) {
	return list.items.filter(function(item) { return ((row[list.key] >> item.id) & 1) === 0; }).length;
}

function addList(box, key, name, need, items, paint) {
	const list = {box: byId(box), key: key, name: name, need: need, items: items, refused: false};
	list.box.setAttribute('aria-label', name);
	items.forEach(function(item) {
		item.button = make('button', '');
		paint(item, item.button);
		item.button.addEventListener('click', function() {
			const row = rows[sel];
			// the last one stays, and the head of the list says why
			list.refused = ((row[key] >> item.id) & 1) === 0 && chosen(list, row) === 1;
			if (list.refused) { render(); return; }
			row[key] ^= 1 << item.id;
			changed();
		});
		list.box.appendChild(item.button);
	});
	list.box.querySelector('.all').addEventListener('click', function() { rows[sel][key] = 0; changed(); });
	return list;
}

function renderList(list, row) {
	list.items.forEach(function(item) { item.button.setAttribute('aria-pressed', ((row[list.key] >> item.id) & 1) === 0); });
	const count = chosen(list, row);
	const refused = list.refused && count === 1;
	const head = list.box.querySelector('b');
	head.textContent = refused ? list.need : list.name;
	head.className = refused ? 'need' : '';
	list.box.querySelector('.all').disabled = count === list.items.length;
	list.refused = false;
}

function render() {
	const current = renderDay();
	const n = rows.length, row = rows[sel];

	byId('used').textContent = tr('Times: ', 'Моменты: ') + (n > 1 ? n : 0) + tr(' of ', ' из ') + max;
	byId('add').disabled = n >= max || lengthOf(sel) < 2;
	const title = byId('title');
	title.textContent = wrong ? tr('Must be between the neighbours', 'Должно быть между соседними')
		: n < 2 ? tr('All day', 'Весь день') : tr('Interval ', 'Интервал ') + (sel + 1) + tr(' of ', ' из ') + n;
	title.className = wrong ? 'wrong' : '';
	if (!wrong && n > 1 && current === sel) title.appendChild(make('small', '', tr('now', 'сейчас')));
	byId('prev').disabled = byId('next').disabled = n < 2;

	byId('ends').style.display = n > 1 ? '' : 'none';
	[row.from, endOf(sel)].forEach(function(m, i) {
		showTime(i, m);
		byId('x' + i).setAttribute('aria-label', tr('Remove ', 'Удалить момент ') + clock(m));
	});

	byId('on').checked = row.on;
	const copy = byId('copy');
	copy.style.display = n > 1 ? '' : 'none';
	copy.innerHTML = '';
	copy.add(new Option(tr('Copy from...', 'Скопировать из...'), ''));
	rows.forEach(function(r, i) { if (i !== sel) copy.add(new Option(spanOf(i) + ', ' + about(r), i)); });

	byId('sets').style.display = row.on ? '' : 'none';
	byId('offNote').style.display = row.on ? 'none' : '';
	byId('offNote').textContent = tr('If it is switched on by hand: brightness ', 'Если включить вручную: яркость ') + row.brightness +
		tr(', effects: ', ', эффектов: ') + chosen(lists.fx, row) + tr(', palettes: ', ', палитр: ') + chosen(lists.pals, row);
	byId('bri').value = row.brightness;
	byId('briVal').textContent = row.brightness;
	renderList(lists.fx, row);
	renderList(lists.pals, row);
}

// --- the unit ---

function say(text, color) {
	byId('result').textContent = text;
	byId('result').style.color = color || '';
	byId('apply').textContent = tr('Apply', 'Применить');
}

function getJson(url) {
	return fetch(url, {cache: 'no-store'}).then(function(r) { if (!r.ok) throw new Error(r.status); return r.json(); });
}

function takeTime(s) {
	now = s.now;
	nowAt = Date.now();
}

function apply() {
	const button = byId('apply');
	const body = JSON.stringify({intervals: rows});
	say('');
	button.disabled = true;
	button.textContent = tr('Saving...', 'Сохраняю...');
	fetch('/api/schedule', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: body})
		.then(function(r) { if (!r.ok) throw new Error(r.status); return r.json(); })
		.then(function(r) {
			dirty = JSON.stringify({intervals: rows}) !== body; // changed again meanwhile
			if (r.unsaved) say(tr('Applied but not written to the flash: the old schedule will be back after a restart',
				'Применено, но не записано во флеш: после перезагрузки вернётся прежнее расписание'), 'red');
			else if (dirty) say(tr('Saved without the latest changes: press “Apply” again',
				'Сохранено без последних изменений: нажмите «Применить» ещё раз'), '#ffa733');
			else say(tr('Saved and applied', 'Сохранено и применено'), '#4c4');
		})
		.catch(function(err) {
			console.log('Schedule error: ' + err);
			say(tr('Not saved: the unit does not answer or refused the schedule', 'Не сохранено: модуль не ответил или отклонил расписание'), 'red');
		})
		.then(function() { button.disabled = false; });
}

// one after another: the web server of the unit has one client at a time
function load() {
	getJson('/api/catalog?lang=' + LANG).then(function(cat) {
		return getJson('/api/state').then(function(state) {
			return getJson('/api/schedule').then(function(s) { begin(cat, state, s); });
		});
	}).catch(function(err) {
		console.log('Load error: ' + err);
		byId('msg').textContent = tr('The unit does not answer, retrying...', 'Нет связи с модулем, повтор...');
		window.setTimeout(load, 2000);
	});
}

function begin(cat, state, s) {
	// Without the 3D map of the garland the effects that draw by it are not listed, as on the main page. Their bits
	// of the sets stay as they are: "All" and a copy of another interval take them along, a button changes its own.
	const effects = cat.effects.filter(function(e) { return e.cyclable && (!e.needsMap || state.mapUsable); });
	lists = {
		fx: addList('fx', 'disabledAnims', tr('Effects', 'Эффекты'), tr('At least one', 'Нужен хотя бы один'), effects, function(e, button) {
			button.textContent = e.title;
			if (e.needsMap) button.appendChild(make('small', '', '3D'));
		}),
		pals: addList('pals', 'disabledPals', tr('Palettes', 'Палитры'), tr('At least one', 'Нужна хотя бы одна'), cat.palettes, function(p, button) {
			const last = p.colors.length + 1;
			button.appendChild(make('i', '')).style.background = 'linear-gradient(90deg, #000, ' + p.colors.map(function(c, i) {
				return c + ' ' + Math.round((i + 1) * 100 / last) + '%';
			}).join(', ') + ', #000)';
			button.appendChild(make('span', '', p.title));
		})
	};
	byId('mapNote').style.display = effects.some(function(e) { return e.needsMap; }) ? '' : 'none';
	rows = s.intervals;
	max = s.max;
	takeTime(s);
	byId('msg').style.display = 'none';
	byId('ed').style.display = '';
	sel = now < 0 ? 0 : indexAt(now);
	say('');
	render();
	window.addEventListener('resize', renderDay);
	window.setInterval(function() {
		renderDay();
		if (now < 0) getJson('/api/schedule').then(function(fresh) { takeTime(fresh); render(); }).catch(function() {});
	}, 10000);
}

function start() {
	[0, 6, 12, 18, 24].forEach(function(hour) {
		const mark = make('div', 'mark', hour);
		mark.style.left = hour * 100 / 24 + '%';
		byId('day').appendChild(mark);
	});
	byId('add').addEventListener('click', addBorder);
	byId('prev').addEventListener('click', function() { show(sel - 1); });
	byId('next').addEventListener('click', function() { show(sel + 1); });
	[0, 1].forEach(function(end) {
		addTime(end);
		byId('x' + end).addEventListener('click', function() { dropBorder(end === 0); });
	});
	byId('on').addEventListener('change', function(e) { rows[sel].on = e.target.checked; changed(); });
	byId('bri').addEventListener('input', function(e) { rows[sel].brightness = Number(e.target.value); changed(); });
	byId('copy').addEventListener('change', function(e) {
		if (e.target.value === '') return;
		rows[sel] = Object.assign({}, rows[Number(e.target.value)], {from: rows[sel].from});
		changed();
	});
	byId('apply').addEventListener('click', apply);
	window.addEventListener('beforeunload', function(e) {
		if (!dirty) return;
		e.preventDefault();
		e.returnValue = '';
	});
	// back from another page the browser may show this one as it was left, and the main page changes the sets too
	window.addEventListener('pageshow', function(e) { if (e.persisted && !dirty) location.reload(); });
	load();
}

document.addEventListener('DOMContentLoaded', start);
