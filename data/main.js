// Liana web UI. The effect and palette lists are built from GET /api/catalog,
// the live state comes from the WebSocket on port 81 (JSON messages, see src/websocket.cpp).
// Three effects are interactive and have buttons of their own below the lists: "paint" opens a page of its own
// (paint.htm), "magic" follows the orientation of the device, "solid color" shows a color wheel and two switches.

const ESP_WS = "ws://" + location.hostname + ":81/";
const LONG_PRESS_MS = 1000;   // long press on an effect/palette excludes it from random cycling in the interval of the schedule it is now
const POINT_INTERVAL_MS = 50; // throttle of orientation messages for the "magic" effect
const MAGIC_KIND = "magic";
const SOLID_KIND = "solid";
const SOLID_INTERVAL_MS = 100;  // throttle of color messages for the "solid color" effect
const SOLID_ECHO_MS = 1000;     // after a change made here, a state the firmware sent before it got the change is ignored
const SOLID_WHITE_ZONE = 0.07;  // part of the wheel radius around the center that gives pure white
const SAVE_MESSAGE_MS = 5000;     // how long a success message stays
const RESTART_MESSAGE_MS = 30000; // the restart message goes away by itself if the reconnect is not seen
const OK_COLOR = '#4c4';
const NOMEM_TEXT = tr('The strip does not work: there is not enough memory for so many LEDs, reduce their number on the “Strip” page',
	'Лента не работает: не хватает памяти на столько светодиодов, уменьшите их число на странице «Лента»');

// outcome of a settings form: the firmware redirects here with ?saved=<outcome> (see src/web.cpp)
const SAVE_MESSAGES = {
	ok: {text: tr('The settings are saved and applied', 'Настройки сохранены и применены'), color: OK_COLOR, hideMs: SAVE_MESSAGE_MS},
	unsaved: {text: tr('The settings are applied but not written to the flash: the old ones will be back after a restart',
		'Настройки применены, но не записаны во флеш: после перезагрузки вернутся прежние'), color: 'red'},
	restart: {text: tr('The settings are saved. There was not enough memory for the new strip parameters, the unit is restarting...',
		'Настройки сохранены. Для новых параметров ленты не хватило памяти, модуль перезагружается...'),
		color: 'orange', restart: true},
	restartold: {text: tr('There was not enough memory for the new strip parameters, and the settings could not be written ' +
		'to the flash: the unit is restarting with the old ones...',
		'Для новых параметров ленты не хватило памяти, а записать настройки во флеш не удалось: ' +
		'модуль перезагружается с прежними...'), color: 'red', restart: true},
	nomem: {text: NOMEM_TEXT, color: 'red'},
	nomemunsaved: {text: NOMEM_TEXT + tr('. The settings are not written to the flash: the old ones will be back after a restart',
		'. Настройки не записаны во флеш: после перезагрузки вернутся прежние'), color: 'red'}
};

let msgKey = null;            // what #savemsg shows now
let msgTimer = null;
let restartExpected = false;  // the firmware announced a restart...
let restartSeen = false;      // ...and the connection has dropped since

let wsconn = null;
let catalog = null;
let lastState = null;         // the latest state message of the firmware
let bAng = 0, gAng = 0;       // device orientation mapped to 0..255 (position, color)
let preAcc = 0;
let lastPointMs = 0;
let presstimer = null;

function byId(id) { return document.getElementById(id); }

function send(msg) {
	if (wsconn && wsconn.readyState === WebSocket.OPEN) {
		wsconn.send(JSON.stringify(msg));
	}
}

function selectedValue(groupName) {
	const ctl = document.querySelector('input[name="' + groupName + '"]:checked');
	return ctl ? Number(ctl.value) : null;
}

// --- controls ---

// adds a radio button with a label to the container; returns the input
function addChoice(container, groupName, id, labelSpan, longPressKind) {
	const input = document.createElement('input');
	input.type = 'radio';
	input.name = groupName;
	input.value = id;
	input.id = groupName + id;
	input.addEventListener('click', onAPChange);

	const label = document.createElement('label');
	label.htmlFor = input.id;
	label.appendChild(labelSpan);
	if (longPressKind) {
		label.dataset.kind = longPressKind;
		label.dataset.index = id;
		label.addEventListener('mousedown', onStartLP);
		label.addEventListener('touchstart', onStartLP, {passive: true});
		label.addEventListener('mouseout', onStopLP);
		label.addEventListener('touchend', onStopLP);
		label.addEventListener('touchcancel', onStopLP);
	}

	container.appendChild(input);
	container.appendChild(label);
	return input;
}

function paletteGradient(colors) {
	// black at both ends, the palette colors evenly in between (as the gradient of a strip would look)
	const stops = ['#000 0%'];
	const n = colors.length;
	for (let i = 0; i < n; i++) {
		stops.push(colors[i] + ' ' + Math.round((i + 1) * 100 / (n + 1)) + '%');
	}
	stops.push('#000 100%');
	return 'linear-gradient(90deg, ' + stops.join(', ') + ')';
}

function renderCatalog(cat) {
	const anims = byId('anims');
	const pals = byId('pals');
	const magic = byId('magicc');
	// where the button of an effect goes, by its kind; a kind that is not here gets no button
	const boxes = {regular: anims, paint: byId('paintc'), magic: magic, solid: byId('solidc')};
	for (const kind in boxes) boxes[kind].innerHTML = '';
	pals.innerHTML = '';
	solidId = null;

	for (const e of cat.effects) {
		const box = boxes[e.kind];
		if (!box) continue;
		const span = document.createElement('span');
		span.textContent = box === anims ? e.title : e.title.toUpperCase();
		const input = addChoice(box, 'a', e.id, span, e.cyclable ? 'anim' : null);
		if (e.kind === SOLID_KIND) solidId = e.id;
		if (e.kind === 'paint') input.addEventListener('click', function() { location.href = 'paint.htm'; });
	}
	// the magic effect needs the device orientation sensors
	magic.style.display = (window.DeviceOrientationEvent && magic.children.length > 0) ? '' : 'none';

	for (const p of cat.palettes) {
		const span = document.createElement('span');
		span.style.background = paletteGradient(p.colors);
		span.title = p.title;
		addChoice(pals, 'p', p.id, span, 'pal');
	}
}

// --- state from the firmware ---

// the interval of the schedule it is now: what is excluded below is excluded in it only
function showInterval(s) {
	const box = byId('ivl');
	const cut = typeof s.from === 'number'; // not when the interval is the whole day
	box.style.display = cut ? '' : 'none';
	if (cut) box.firstChild.textContent = tr('Interval ', 'Интервал ') + clock(s.from) + ' – ' + clock(s.to);
}

function applyState(s) {
	byId('onBox').checked = s.on;
	byId('mainControls').style.display = s.on ? '' : 'none';
	if (s.on) {
		const animctl = byId('a' + s.anim);
		if (animctl) animctl.checked = true;
	}
	const palctl = byId('p' + s.pal);
	if (palctl) palctl.checked = true;

	lastState = s;
	showInterval(s);

	// An effect that draws by the positions of the LEDs cannot be selected without the map of the mapper app:
	// its button is not shown then, "paint" included, and one line below the lists tells there is more to get.
	// (A unit that can never have the map lists no such effects, so it has no line either.)
	// Some of them are for a garland that goes round a tree, and the map tells whether it does. On another
	// garland the button is grey like that of an effect excluded from cycling, so the hint names it.
	let noMap = false;
	const noTreeTitles = [];
	for (const e of catalog.effects) {
		const ctl = byId('a' + e.id);
		if (!ctl) continue;
		const hidden = e.needsMap === true && !s.mapUsable;
		const noTree = !hidden && e.needsTree === true && !s.mapTree;
		if (hidden) noMap = true;
		if (noTree) noTreeTitles.push(tr('“' + e.title + '”', '«' + e.title + '»'));
		if (e.needsMap) ctl.nextSibling.style.display = hidden ? 'none' : ''; // the label is the button
		if (e.cyclable || e.needsMap) {
			ctl.disabled = hidden || noTree || (e.cyclable && ((s.disabledAnims >> e.id) & 1) === 1);
		}
	}
	const hint = byId('nomapmsg');
	const hints = [];
	if (noMap) hints.push(tr('More effects open once the Liana Mapper app has made the 3D map of the garland.',
		'Дополнительные эффекты откроются после съёмки 3D-карты гирлянды приложением Liana Mapper.'));
	const trees = noTreeTitles.join(', ');
	if (trees !== '') hints.push(tr(
		(noTreeTitles.length === 1 ? 'The effect ' + trees + ' plays' : 'The effects ' + trees + ' play') +
		' only on a garland wound round a tree, and by its 3D map this one is not.',
		(noTreeTitles.length === 1 ? 'Эффект ' + trees + ' играет' : 'Эффекты ' + trees + ' играют') +
		' только на гирлянде, намотанной на ёлку, а по 3D-карте эта гирлянда не такая.'));
	hint.textContent = hints.join(' ');
	hint.style.display = hints.length > 0 ? '' : 'none';
	for (const p of catalog.palettes) {
		const ctl = byId('p' + p.id);
		if (ctl) ctl.disabled = ((s.disabledPals >> p.id) & 1) === 1;
	}
	updateSensors(s.on ? s.anim : null);
	showSolid(s.on && s.anim === solidId);
	if (s.solid) applySolidState(s.solid); // missing in older firmware
	// the LED mapper app is filming the strip (anim is 103 then, which has no button); a banner of its own,
	// #savemsg belongs to the messages below
	byId('mapmsg').style.display = s.mapping ? '' : 'none';
	showLedsState(s);
}

// --- user actions ---

function onOnBoxChange() {
	const pal = selectedValue('p');
	if (byId('onBox').checked) {
		send({cmd: 'set', anim: 0, pal: pal === null ? 0 : pal});
	} else {
		send({cmd: 'set', anim: 255, pal: pal === null ? 0 : pal});
	}
}

function onAPChange() {
	const anim = selectedValue('a');
	const pal = selectedValue('p');
	if (anim === null || pal === null) return;
	send({cmd: 'set', anim: anim, pal: pal});
	updateSensors(anim);
	// the panel opens below the button, which is the last one on the page
	if (showSolid(anim === solidId)) byId('solidp').scrollIntoView({block: 'nearest', behavior: 'smooth'});
	onStopLP();
}

function onStartLP(e) {
	const label = e.currentTarget;
	const kind = label.dataset.kind;
	const index = Number(label.dataset.index);
	onStopLP();
	presstimer = setTimeout(function() {
		presstimer = null;
		if (lastState === null) return;
		// by the mask rather than by the look of the button: an effect for a tree is grey on another garland as well
		const mask = kind === 'anim' ? lastState.disabledAnims : lastState.disabledPals;
		send({cmd: 'enable', kind: kind, index: index, enabled: ((mask >> index) & 1) === 1});
	}, LONG_PRESS_MS);
}

function onStopLP() {
	if (presstimer !== null) {
		clearTimeout(presstimer);
		presstimer = null;
	}
}

// --- "magic" effect: device orientation ---

let magicId = null;

function updateSensors(animId) {
	if (catalog === null) return;
	if (magicId === null) {
		const m = catalog.effects.find(function(e) { return e.kind === MAGIC_KIND; });
		if (!m) return;
		magicId = m.id;
	}
	const wanted = (animId === magicId);
	if (wanted && !sensorsOn) {
		window.addEventListener("deviceorientation", handleOrientation, true);
		window.addEventListener("devicemotion", handleMotion, true);
		sensorsOn = true;
	} else if (!wanted && sensorsOn) {
		window.removeEventListener("deviceorientation", handleOrientation, true);
		window.removeEventListener("devicemotion", handleMotion, true);
		sensorsOn = false;
	}
}
let sensorsOn = false;

function handleOrientation(e) {
	if (e.beta > -45 && e.beta < 45) {
		bAng = Math.floor((Number(e.beta) + 45) * 255 / 90);
		gAng = Math.floor((Number(e.gamma) + 90) * 255 / 180);
		const now = Date.now();
		if (now - lastPointMs >= POINT_INTERVAL_MS) {
			lastPointMs = now;
			send({cmd: 'point', pos: bAng, color: gAng, boom: false});
		}
	}
}

function handleMotion(e) {
	if (preAcc > 10 && e.acceleration.y < 10) {
		send({cmd: 'point', pos: bAng, color: gAng, boom: true});
	}
	preAcc = e.acceleration.y;
}

// --- "solid color" effect: color wheel and switches ---
// The panel is shown while the effect plays. The wheel is HSV at full value: the hue goes around
// (red at the top, clockwise), the saturation grows from the white center to the rim; the brightness
// is that of the strip. The firmware crossfades from one color to the next (see src/anim_solid.cpp).

let solidId = null;          // id of the effect, null when the firmware does not have it
let solidHue = 0;            // the picked color: hue in degrees...
let solidSat = 1;            // ...and saturation 0..1
let solidPointer = null;     // id of the pointer (finger, mouse) that is on the wheel now
let solidChangedMs = 0;      // when the user last changed the color or a switch here
let solidSentMs = 0;         // when the color was last sent
let solidTimer = null;       // delayed sending of the latest color

// HSV with full value to [r, g, b]
function hueSatToRgb(h, s) {
	function channel(n) {
		const k = (n + h / 60) % 6;
		return Math.round(255 * (1 - s * Math.max(0, Math.min(k, 4 - k, 1))));
	}
	return [channel(5), channel(3), channel(1)];
}

// the opposite; the value is dropped, the wheel has no place for it
function rgbToHueSat(r, g, b) {
	const max = Math.max(r, g, b);
	const d = max - Math.min(r, g, b);
	if (max === 0 || d === 0) return {h: 0, s: 0};
	let h;
	if (max === r) h = ((g - b) / d) % 6;
	else if (max === g) h = (b - r) / d + 2;
	else h = (r - g) / d + 4;
	h *= 60;
	if (h < 0) h += 360;
	return {h: h, s: d / max};
}

function solidHex() {
	return '#' + hueSatToRgb(solidHue, solidSat).map(function(v) {
		return (v < 16 ? '0' : '') + v.toString(16);
	}).join('').toUpperCase();
}

function placeSolidDot() {
	const dot = byId('wheelDot');
	const a = solidHue * Math.PI / 180;
	dot.style.left = (50 + 50 * solidSat * Math.sin(a)) + '%';
	dot.style.top = (50 - 50 * solidSat * Math.cos(a)) + '%';
	dot.style.backgroundColor = solidHex();
}

// shows or hides the panel; true when it has just appeared
function showSolid(wanted) {
	const panel = byId('solidp');
	const was = panel.style.display !== 'none';
	panel.style.display = wanted ? '' : 'none';
	if (!wanted) {
		solidPointer = null;
		if (solidTimer !== null) {
			window.clearTimeout(solidTimer);
			solidTimer = null;
		}
	}
	return wanted && !was;
}

// color and switches from the firmware: the initial ones, and changes made on another device
function applySolidState(st) {
	// what the user is doing here is newer; the page asks for the state every 5 s, so it catches up later
	if (solidPointer !== null || solidTimer !== null || Date.now() - solidChangedMs < SOLID_ECHO_MS) return;
	const m = /^#([0-9a-f]{2})([0-9a-f]{2})([0-9a-f]{2})$/i.exec(st.color || '');
	// the color picked here comes back as it was sent: the dot stays where the finger left it
	if (m && st.color.toUpperCase() !== solidHex()) {
		const hs = rgbToHueSat(parseInt(m[1], 16), parseInt(m[2], 16), parseInt(m[3], 16));
		solidHue = hs.h;
		solidSat = hs.s;
	}
	placeSolidDot();
	byId('solidFlicker').checked = !!st.flicker;
	byId('solidSparks').checked = !!st.sparks;
}

function sendSolidColor() {
	solidTimer = null;
	solidSentMs = Date.now();
	solidChangedMs = solidSentMs;
	send({cmd: 'solid', color: solidHex()});
}

function pickSolidColor(e) {
	const rect = byId('wheel').getBoundingClientRect();
	const radius = rect.width / 2;
	if (radius <= 0) return;
	const dx = e.clientX - (rect.left + radius);
	const dy = e.clientY - (rect.top + radius);
	const sat = Math.min(1, Math.sqrt(dx * dx + dy * dy) / radius);
	solidSat = sat < SOLID_WHITE_ZONE ? 0 : sat;
	if (dx !== 0 || dy !== 0) solidHue = (Math.atan2(dx, -dy) * 180 / Math.PI + 360) % 360;
	solidChangedMs = Date.now();
	placeSolidDot();

	// at most one message per SOLID_INTERVAL_MS; the delayed one takes whatever color is the latest by then,
	// so the color the finger stops at is always sent
	if (solidTimer !== null) return;
	const wait = SOLID_INTERVAL_MS - (Date.now() - solidSentMs);
	if (wait <= 0) {
		sendSolidColor();
	} else {
		solidTimer = window.setTimeout(sendSolidColor, wait);
	}
}

function onSolidSwitch(e) {
	const msg = {cmd: 'solid'};
	msg[e.currentTarget === byId('solidFlicker') ? 'flicker' : 'sparks'] = e.currentTarget.checked;
	solidChangedMs = Date.now();
	send(msg);
}

function initSolid() {
	const wheel = byId('wheel');
	wheel.addEventListener('pointerdown', function(e) {
		if (solidPointer !== null || (e.pointerType === 'mouse' && e.button !== 0)) return;
		solidPointer = e.pointerId;
		// the finger may leave the wheel while it is down
		try { wheel.setPointerCapture(e.pointerId); } catch (err) { /* the pointer is gone already */ }
		e.preventDefault();
		pickSolidColor(e);
	});
	wheel.addEventListener('pointermove', function(e) {
		if (e.pointerId === solidPointer) pickSolidColor(e);
	});
	function release(e) {
		if (e.pointerId !== solidPointer) return;
		solidPointer = null;
		solidChangedMs = Date.now();
	}
	wheel.addEventListener('pointerup', release);
	wheel.addEventListener('pointercancel', release);
	wheel.addEventListener('lostpointercapture', release);

	// browsers without pointer events (iOS before 13): touch and mouse events instead
	if (!window.PointerEvent) {
		const touch = function(e) {
			e.preventDefault(); // no scrolling of the page
			if (e.type === 'touchstart') solidPointer = -1;
			if (solidPointer !== null) pickSolidColor(e.targetTouches[0]);
		};
		const touchEnd = function() {
			solidPointer = null;
			solidChangedMs = Date.now();
		};
		wheel.addEventListener('touchstart', touch, {passive: false});
		wheel.addEventListener('touchmove', touch, {passive: false});
		wheel.addEventListener('touchend', touchEnd);
		wheel.addEventListener('touchcancel', touchEnd);
		wheel.addEventListener('mousedown', function(e) {
			if (e.button === 0) pickSolidColor(e);
		});
	}

	byId('solidFlicker').addEventListener('change', onSolidSwitch);
	byId('solidSparks').addEventListener('change', onSolidSwitch);
	placeSolidDot();
}

// --- connection ---

function keepAlive() {
	send({cmd: 'info'});
	window.setTimeout(keepAlive, 5000);
}

function connectws() {
	wsconn = new WebSocket(ESP_WS, ['arduino']);
	byId('dscon').innerText = tr('Connecting...', 'Соединение...');
	wsconn.onopen = function () {
		send({cmd: 'info'});
		byId('dscon').style.display = 'none';
		byId('allc').style.display = '';
		onReconnected();
	};
	wsconn.onerror = function (error) {
		console.log('WS error ' + error);
	};
	wsconn.onmessage = function (e) {
		let msg;
		try {
			msg = JSON.parse(e.data);
		} catch (err) {
			console.log('Bad message: ' + e.data);
			return;
		}
		if (msg.type === 'state') {
			applyState(msg);
		}
	};
	wsconn.onclose = function () {
		if (restartExpected) restartSeen = true;
		byId('dscon').style.display = '';
		byId('allc').style.display = 'none';
		byId('dscon').innerText = tr('No connection, retrying...', 'Нет соединения, повтор...');
		window.setTimeout(connectws, 1000);
	};
}

function loadCatalog() {
	fetch('/api/catalog?lang=' + LANG, {cache: 'no-cache'})
		.then(function(r) { if (!r.ok) throw new Error(r.status); return r.json(); })
		.then(function(cat) {
			catalog = cat;
			renderCatalog(cat);
			connectws();
			keepAlive();
		})
		.catch(function(err) {
			// the announced restart came before the page got connected
			if (restartExpected) restartSeen = true;
			byId('dscon').innerText = tr('The unit does not answer, retrying...', 'Нет связи с модулем, повтор...');
			console.log('Catalog error: ' + err);
			window.setTimeout(loadCatalog, 2000);
		});
}

// --- messages above the controls ---

function showMessage(key, text, color, hideMs) {
	const el = byId('savemsg');
	hideMessage();
	msgKey = key;
	el.textContent = text;
	el.style.color = color;
	el.style.display = '';
	if (hideMs) msgTimer = window.setTimeout(hideMessage, hideMs);
}

function hideMessage() {
	if (msgTimer !== null) {
		window.clearTimeout(msgTimer);
		msgTimer = null;
	}
	msgKey = null;
	byId('savemsg').style.display = 'none';
}

function showSaveOutcome() {
	const match = /[?&]saved=([a-z]+)/.exec(location.search);
	if (!match) return;
	// a reload or a bookmark must not show the message again
	if (window.history && history.replaceState) history.replaceState(null, '', location.pathname);
	const msg = SAVE_MESSAGES[match[1]];
	if (!msg) return;
	if (msg.restart) {
		restartExpected = true;
		window.setTimeout(function() {
			if (!restartExpected) return;
			restartExpected = false;
			if (msgKey === match[1]) hideMessage();
		}, RESTART_MESSAGE_MS);
	}
	showMessage(match[1], msg.text, msg.color, msg.hideMs);
}

// the strip is stopped for lack of memory (ledsOk is missing in older firmware); while a restart is
// scheduled (announced to this page, or "restarting" for a save made from another one) the engine
// is stopped on purpose
function showLedsState(s) {
	const shown = (msgKey === 'nomem' || msgKey === 'nomemunsaved');
	if (s.ledsOk === false && !restartExpected && !s.restarting) {
		if (!shown) showMessage('nomem', NOMEM_TEXT, 'red');
	} else if (shown) {
		hideMessage();
	}
}

function onReconnected() {
	if (restartExpected && restartSeen) {
		restartExpected = false;
		showMessage('restarted', tr('The unit has restarted', 'Модуль перезагружен'), OK_COLOR, SAVE_MESSAGE_MS);
	}
}

function start() {
	byId('onBox').addEventListener('change', onOnBoxChange);
	initSolid();
	showSaveOutcome();
	loadCatalog();
}

document.addEventListener("DOMContentLoaded", start);
