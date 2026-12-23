// Liana painting page: a 3D model of the garland, made of the stored LED map, that is painted with a brush.
// What is painted goes to the unit at once and is shown by the "paint" effect (docs/mapping.md, section 9.5).
//
// The model is a body of revolution about the axis of the map. Everything below is in its units: the model is
// 1 high, z goes from 0 at the foot to 1 at the top, x and y are 0 on the axis; x grows to the right of a viewer
// at the front and y away from that viewer, as in the map.
// Only the LEDs are painted. A LED belongs to the point of the surface at its height and azimuth, however deep in the
// branches it sits, and is drawn there; the surface between the LEDs takes its color from the nearest of them.

const WS_URL = 'ws://' + location.hostname + ':81/';
const INFO_MS = 5000;        // the state is asked for this often; at night that also keeps the picture on the garland
const SEND_MS = 50;          // at most one message with colors in this time...
const SEND_LEDS = 100;       // ...with at most this many LEDs: it fits one TCP segment of an ESP8266 (536 bytes)
const PAINT_MSG_TYPE = 0x50; // src/paint.h
const PAINT_RECORD_SIZE = 5;

// the brushes to choose from: 10, 20 and 40% of the height of the model across
const BRUSHES = [
	[0.05, tr('Narrow brush', 'Узкая кисть')], [0.1, tr('Medium brush', 'Средняя кисть')], [0.2, tr('Wide brush', 'Широкая кисть')]
];
const BRUSH_CORE = 0.5;      // part of the radius where the paint replaces what was there; farther out they mix

const FLOW_TIME = 3;         // after a stroke its paint flows down the tree for this many seconds...
const FLOW_WAY = 1;          // ...this many radii of the brush far, that is half its width

const TURN_SPEED = 90;       // degrees a second: an arrow held down turns the model faster and faster up to this...
const TURN_RAMP = 1;         // ...in this many seconds

const PALETTE = [
	['#FF0000', tr('Red', 'Красный')], ['#FF5000', tr('Orange', 'Оранжевый')],
	['#FFA000', tr('Amber', 'Янтарный')], ['#FFFF00', tr('Yellow', 'Жёлтый')],
	['#80FF00', tr('Lime', 'Салатовый')], ['#00FF00', tr('Green', 'Зелёный')],
	['#00FF80', tr('Mint', 'Мятный')], ['#00FFFF', tr('Cyan', 'Голубой')],
	['#0080FF', tr('Azure', 'Лазурный')], ['#0000FF', tr('Blue', 'Синий')],
	['#8000FF', tr('Violet', 'Фиолетовый')], ['#FF00FF', tr('Magenta', 'Пурпурный')],
	['#FF0080', tr('Raspberry', 'Малиновый')], ['#FFB060', tr('Warm white', 'Тёплый белый')],
	['#FFFFFF', tr('White', 'Белый')], ['#000000', tr('Black: wipe off', 'Чёрный: стереть')]
];

const ROWS = 128;            // the radius of the model is tabulated at ROWS + 1 heights
const COLS = 64;             // sides of the mesh
const TEX_W = 64;            // the texture with the paint; both sizes are powers of two, it wraps round the model
const TEX_H = 64;

function byId(id) { return document.getElementById(id); }

function clamp(v, lo, hi) { return v < lo ? lo : v > hi ? hi : v; }

// ---------- the LED map ----------

// Reads ledmap.bin (docs/mapping.md, section 3). Returns the number of LEDs, their coordinates (x, y, z each) and
// which of them the map knows; the others are placed between their neighbours along the wire, as the firmware
// does (src/led_geometry.h). null when it is not a map.
function parseMap(buffer) {
	const v = new DataView(buffer);
	if (buffer.byteLength < 16 || v.getUint32(0) !== 0x4C4D4150 || v.getUint8(4) !== 1 || v.getUint16(8, true) !== 8) return null;
	const count = v.getUint16(6, true);
	if (buffer.byteLength !== 16 + 8 * count) return null;

	const pos = new Float64Array(3 * count);
	const known = new Uint8Array(count);
	let last = -1;
	for (let i = 0; i < count; i++) {
		const at = 16 + 8 * i;
		if (v.getUint8(at + 6) === 0) continue;
		known[i] = 1;
		for (let a = 0; a < 3; a++) pos[3 * i + a] = v.getInt16(at + 2 * a, true) / 32767;
		for (let j = last + 1; j < i; j++) {
			const t = last < 0 ? 1 : (j - last) / (i - last);
			for (let a = 0; a < 3; a++) {
				const from = last < 0 ? 0 : pos[3 * last + a];
				pos[3 * j + a] = from + (pos[3 * i + a] - from) * t;
			}
		}
		last = i;
	}
	if (last < 0) return null;
	for (let j = last + 1; j < count; j++) {
		for (let a = 0; a < 3; a++) pos[3 * j + a] = pos[3 * last + a];
	}
	return {count: count, pos: pos, known: known};
}

// ---------- the model ----------

function median(values) {
	const s = Array.from(values).sort(function(a, b) { return a - b; });
	return s.length ? s[s.length >> 1] : 0;
}

// solves a x = b in place (Gauss with pivoting), a is an array of rows
function solve(a, b) {
	const n = b.length;
	for (let c = 0; c < n; c++) {
		let p = c;
		for (let r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[p][c])) p = r;
		const row = a[c]; a[c] = a[p]; a[p] = row;
		const v = b[c]; b[c] = b[p]; b[p] = v;
		for (let r = c + 1; r < n; r++) {
			const k = a[r][c] / a[c][c];
			if (k === 0) continue;
			for (let j = c; j < n; j++) a[r][j] -= k * a[c][j];
			b[r] -= k * b[c];
		}
	}
	for (let c = n - 1; c >= 0; c--) {
		for (let j = c + 1; j < n; j++) b[c] -= a[c][j] * b[j];
		b[c] /= a[c][c];
	}
	return b;
}

// The radius of the garland at `knots` heights evenly from 0 to 1, fitted to LEDs at heights h[] (0..1) and
// distances r[] from the axis. A smooth curve through the outer LEDs: those outside it pull nine times as hard as
// those inside, which sit in the branches; a LED far off (an error of the map) counts little. Where there are no
// LEDs, and at the ends, the curve goes on straight, so a tree gets its pointed top.
function fitRadius(h, r, knots) {
	const n = h.length;
	const OUTSIDE = 0.9, SMOOTH = 0.6, ROUNDS = 15;
	const weight = new Float64Array(n).fill(1);
	const off = new Float64Array(n);
	let f = null;
	for (let round = 0; round < ROUNDS; round++) {
		const a = [];
		const b = new Float64Array(knots);
		for (let k = 0; k < knots; k++) a.push(new Float64Array(knots));
		let total = 0;
		for (let i = 0; i < n; i++) {
			const at = h[i] * (knots - 1);
			const k = Math.min(knots - 2, Math.floor(at));
			const t = at - k, s = 1 - t, w = weight[i];
			a[k][k] += w * s * s;
			a[k][k + 1] += w * s * t;
			a[k + 1][k] += w * s * t;
			a[k + 1][k + 1] += w * t * t;
			b[k] += w * s * r[i];
			b[k + 1] += w * t * r[i];
			total += w;
		}
		const bend = SMOOTH * total;
		const c = [1, -2, 1];
		for (let k = 0; k < knots - 2; k++) {
			for (let i = 0; i < 3; i++) for (let j = 0; j < 3; j++) a[k + i][k + j] += bend * c[i] * c[j];
		}
		for (let k = 0; k < knots; k++) a[k][k] += 1e-9 * (total + 1); // all the LEDs at one height
		f = solve(a, b);

		for (let i = 0; i < n; i++) {
			const at = h[i] * (knots - 1);
			const k = Math.min(knots - 2, Math.floor(at));
			off[i] = r[i] - (f[k] + (f[k + 1] - f[k]) * (at - k));
		}
		const usual = 4 * Math.max(median(off.map(Math.abs)), 0.01 * median(r), 1e-6);
		for (let i = 0; i < n; i++) {
			const far = Math.abs(off[i]) / usual;
			weight[i] = (off[i] > 0 ? OUTSIDE : 1 - OUTSIDE) / (far > 1 ? far * far : 1);
		}
	}
	return f;
}

// The model of a map: the table of its radius and where every LED is on its surface.
function buildModel(map) {
	const heights = [], radii = [];
	let zMin = Infinity, zMax = -Infinity, rMax = 0;
	for (let i = 0; i < map.count; i++) {
		if (!map.known[i]) continue; // the guesses between the neighbours cut the corners
		const z = map.pos[3 * i + 2];
		const r = Math.hypot(map.pos[3 * i], map.pos[3 * i + 1]);
		heights.push(z);
		radii.push(r);
		zMin = Math.min(zMin, z);
		zMax = Math.max(zMax, z);
		rMax = Math.max(rMax, r);
	}
	// a garland that lies flat still gets a model with a side to paint on
	const low = Math.max(0.4 * rMax, 1e-3) - (zMax - zMin);
	if (low > 0) {
		zMin -= low / 2;
		zMax += low / 2;
	}
	const height = zMax - zMin;
	const KNOTS = 25;
	const fit = fitRadius(heights.map(function(z) { return (z - zMin) / height; }), radii, KNOTS);
	const least = 0.02 * height;
	function fitted(z) { // beyond the LEDs the radius stays as it is at the end
		const at = clamp((z - zMin) / height, 0, 1) * (KNOTS - 1);
		const k = Math.min(KNOTS - 2, Math.floor(at));
		return Math.max(least, fit[k] + (fit[k + 1] - fit[k]) * (at - k));
	}

	// a little room below the lowest LED, and a point on top of the highest one
	const top = zMax + clamp(fitted(zMax), 0.03 * height, 0.12 * height);
	const foot = zMin - 0.03 * height;
	const unit = top - foot;
	const radius = new Float64Array(ROWS + 1);
	let widest = 0;
	for (let j = 0; j <= ROWS; j++) {
		const z = foot + unit * j / ROWS;
		radius[j] = (z <= zMax ? fitted(z) : fitted(zMax) * (top - z) / (top - zMax)) / unit;
		widest = Math.max(widest, radius[j]);
	}

	const built = {count: map.count, radius: radius, widest: widest,
		leds: new Float32Array(3 * map.count), normals: new Float32Array(3 * map.count)};
	for (let i = 0; i < map.count; i++) {
		const z = clamp((map.pos[3 * i + 2] - foot) / unit, 0, 1);
		const az = Math.atan2(map.pos[3 * i + 1], map.pos[3 * i]);
		const r = radiusAt(built, z);
		built.leds.set([r * Math.cos(az), r * Math.sin(az), z], 3 * i);
		built.normals.set(normalAt(built, z, az), 3 * i);
	}
	return built;
}

function radiusAt(m, z) {
	const at = clamp(z, 0, 1) * ROWS;
	const j = Math.min(ROWS - 1, Math.floor(at));
	return m.radius[j] + (m.radius[j + 1] - m.radius[j]) * (at - j);
}

// the direction out of the surface at a height and an azimuth
function normalAt(m, z, az) {
	const low = Math.max(0, z - 1 / ROWS), high = Math.min(1, z + 1 / ROWS);
	const slope = (radiusAt(m, high) - radiusAt(m, low)) / (high - low);
	const n = 1 / Math.hypot(1, slope);
	return [n * Math.cos(az), n * Math.sin(az), -n * slope];
}

// the point of the surface that is `way` below another one, measured along the surface; no lower than the foot
function below(m, point, way) {
	const az = Math.atan2(point[1], point[0]);
	const normal = normalAt(m, point[2], az);
	const z = Math.max(0, point[2] - way * Math.hypot(normal[0], normal[1]));
	const r = radiusAt(m, z);
	return [r * Math.cos(az), r * Math.sin(az), z];
}

// ---------- the view ----------

// The model is seen from the middle of its height. turn: degrees from -180 to 180, 0 is the front, and the near side
// goes to the right as it grows; size in CSS pixels.
const view = {turn: 0, width: 1, height: 1};

// the eye, the directions of the screen and the focal length (pixels) for the model in the view
function camera(m) {
	const reach = Math.hypot(0.5, m.widest);
	const distance = 4 * reach;
	const az = -Math.PI / 2 - view.turn * Math.PI / 180;
	const ca = Math.cos(az), sa = Math.sin(az);
	return {
		reach: reach,
		distance: distance,
		eye: [distance * ca, distance * sa, 0.5],
		forward: [-ca, -sa, 0],
		right: [-sa, ca, 0],
		up: [0, 0, 1],
		focal: distance * Math.min(view.width / 2 / (1.12 * m.widest), view.height / 2 / (1.06 * reach))
	};
}

// the point of the surface under the point (x, y) of the view, CSS pixels; null beside the model
function pick(m, x, y) {
	const cam = camera(m);
	const sx = (x - view.width / 2) / cam.focal, sy = (view.height / 2 - y) / cam.focal;
	const dir = [0, 1, 2].map(function(a) { return cam.forward[a] + sx * cam.right[a] + sy * cam.up[a]; });
	function inside(t) {
		const z = cam.eye[2] + t * dir[2];
		if (z < 0 || z > 1) return false;
		const px = cam.eye[0] + t * dir[0], py = cam.eye[1] + t * dir[1];
		const r = radiusAt(m, z);
		return px * px + py * py <= r * r;
	}
	const from = cam.distance - 1.1 * cam.reach, step = 2.2 * cam.reach / 250;
	for (let i = 1; i <= 250; i++) {
		let b = from + i * step;
		if (!inside(b)) continue;
		let a = b - step;
		for (let k = 0; k < 12; k++) {
			const mid = (a + b) / 2;
			if (inside(mid)) b = mid; else a = mid;
		}
		return [cam.eye[0] + b * dir[0], cam.eye[1] + b * dir[1], cam.eye[2] + b * dir[2]];
	}
	return null;
}

// ---------- the paint ----------

let model = null;
let leds = new Uint8Array(0);                          // the picture: r, g, b of every LED

// A stroke goes from the touch of the brush to its lift. A LED takes the paint of a stroke once, as much as the middle
// of the brush has come near it: however slowly or often it goes over the same place, a stroke keeps its soft edge.
// Then the paint flows down: the whole stroke slides along the surface, fast at first and slower and slower, and
// leaves its paint where it passes. Several strokes may be flowing at once, and one more be painted meanwhile, so
// the wet strokes are kept apart: a LED has the color of the dry picture with the paint of each of them over it,
// the later ones on top.
let dry = new Float64Array(0);  // r, g, b of every LED without the wet strokes, not rounded
let wet = [];                   // the strokes, the earliest first
let stroke = null;              // the one that is being painted, the last of them
let flowTimer = null;

function beginStroke(color, radius) {
	stroke = {
		color: color,
		radius: radius,
		wipes: color.every(function(c) { return c === 0; }), // black is no paint: it takes the paint off and does not flow
		cover: new Float32Array(model.count), // the share of its paint in every LED
		places: new Map(),  // where the brush has been: the lowest point in each cell of a grid
		points: [],         // the same after the lift; they slide down
		lifted: 0,          // when that was, ms
		flowed: 0,          // how far they have slid
		done: false
	};
	wet.push(stroke);
}

function endStroke() {
	stroke.points = Array.from(stroke.places.values());
	stroke.lifted = performance.now();
	stroke.done = stroke.wipes;
	stroke = null;
	if (flowTimer === null) flowOn();
}

// how much of the paint a brush leaves at a distance from its middle, given squared: 1 is nothing but paint
function brushCover(d2, radius) {
	const t = Math.sqrt(d2) / radius;
	if (t <= BRUSH_CORE) return 1;
	if (t >= 1) return 0;
	const k = (1 - t) / (1 - BRUSH_CORE);
	return k * k * (3 - 2 * k);
}

function mix(before, color, cover) { return before + (color - before) * cover; }

// works out the color of a LED from the dry picture and the wet strokes
function mixLed(i) {
	let changed = false;
	for (let c = 0; c < 3; c++) {
		let v = dry[3 * i + c];
		for (const s of wet) v = mix(v, s.color[c], s.cover[i]);
		v = Math.round(v);
		if (leds[3 * i + c] === v) continue;
		leds[3 * i + c] = v;
		changed = true;
	}
	if (changed) markLed(i);
}

// the paint of a stroke round a point of the surface
function cover(s, point) {
	const places = model.leds, reach = s.radius * s.radius;
	for (let i = 0; i < model.count; i++) {
		const dz = places[3 * i + 2] - point[2];
		if (dz >= s.radius || dz <= -s.radius || s.cover[i] === 1) continue;
		const dx = places[3 * i] - point[0], dy = places[3 * i + 1] - point[1];
		const d2 = dx * dx + dy * dy + dz * dz;
		if (d2 >= reach) continue;
		const share = brushCover(d2, s.radius);
		if (share <= s.cover[i]) continue;
		s.cover[i] = share;
		mixLed(i);
	}
}

// the brush at a point of the surface
function dab(point) {
	// The point is kept for the flow. Only the lowest of those close together: the others flow over the same LEDs, and
	// scribbling on one place would gather thousands.
	const key = point.map(function(v) { return Math.round(4 * v / stroke.radius); }).join();
	const kept = stroke.places.get(key);
	if (kept === undefined || point[2] < kept[2]) stroke.places.set(key, point);

	// paint that has been wiped off flows no more
	if (stroke.wipes) {
		wet.forEach(function(s) {
			s.points = s.points.filter(function(p) {
				return Math.hypot(p[0] - point[0], p[1] - point[1], p[2] - point[2]) >= stroke.radius;
			});
		});
	}
	cover(stroke, point);
}

// moves the paint of the finished strokes to where it is at the time `now`, ms; Infinity: to the end of its way
function flow(now) {
	wet.forEach(function(s) {
		if (s === stroke || s.done) return;
		const left = 1 - clamp((now - s.lifted) / 1000 / FLOW_TIME, 0, 1);
		const way = FLOW_WAY * s.radius * (1 - left * left);
		const steps = Math.ceil((way - s.flowed) / (s.radius / 4)); // short enough to miss no LED on the way
		for (let k = 0; k < steps; k++) {
			s.points = s.points.map(function(p) { return below(model, p, (way - s.flowed) / steps); });
			s.points.forEach(function(p) { cover(s, p); });
		}
		s.flowed = way;
		s.done = left === 0;
	});
	while (wet.length > 0 && wet[0].done) dryFirst();
}

// the earliest of the wet strokes becomes a part of the dry picture; the colors of the LEDs stay as they are
function dryFirst() {
	const s = wet.shift();
	for (let i = 0; i < dry.length; i++) dry[i] = mix(dry[i], s.color[i % 3], s.cover[Math.floor(i / 3)]);
}

// the paint stops where it is
function dryAll() {
	while (wet.length > 0) dryFirst();
	stroke = null;
}

function flowOn() {
	flowTimer = null;
	flow(performance.now());
	if (wet.some(function(s) { return s !== stroke; })) flowTimer = window.setTimeout(flowOn, SEND_MS);
	redraw();
}

// The paint of the surface is worked out from the colors of the LEDs and nothing else, for that is all the unit keeps:
// a picture looks the same while it is painted and when the page is opened again. Every texel has the mean of all the
// LEDs, the nearest ones counting most.
const texture = new Uint8ClampedArray(4 * TEX_W * TEX_H); // r, g, b, - of a texel
let surface = null; // of the texels: places, sums of the weights of all the LEDs, weights of one, exact colors; the picture shown

// how much a LED counts in each of the texels; the array is the same for every call
function weightsOf(led) {
	const places = surface.places, one = surface.one;
	const x = model.leds[3 * led], y = model.leds[3 * led + 1], z = model.leds[3 * led + 2];
	for (let t = 0; t < one.length; t++) {
		const dx = places[3 * t] - x, dy = places[3 * t + 1] - y, dz = places[3 * t + 2] - z;
		const d = dx * dx + dy * dy + dz * dz + 0.02 * 0.02;
		one[t] = 1 / (d * d);
	}
	return one;
}

// the surface of a new model, with no paint
function setUpSurface() {
	const texels = TEX_W * TEX_H;
	const places = new Float64Array(3 * texels), all = new Float64Array(texels);
	for (let t = 0; t < texels; t++) {
		const az = (t % TEX_W + 0.5) / TEX_W * 2 * Math.PI, z = (Math.floor(t / TEX_W) + 0.5) / TEX_H;
		const r = radiusAt(model, z);
		places[3 * t] = r * Math.cos(az);
		places[3 * t + 1] = r * Math.sin(az);
		places[3 * t + 2] = z;
	}
	surface = {places: places, all: all, one: new Float64Array(texels), colors: new Float64Array(3 * texels),
		leds: new Uint8Array(3 * model.count)};
	for (let i = 0; i < model.count; i++) {
		const one = weightsOf(i);
		for (let t = 0; t < texels; t++) all[t] += one[t];
	}
}

// brings the surface up to the colors of the LEDs; only those that have changed cost time
function paintSurface() {
	const all = surface.all, colors = surface.colors, pixels = texture, texels = all.length;
	for (let i = 0; i < model.count; i++) {
		const r = leds[3 * i] - surface.leds[3 * i];
		const g = leds[3 * i + 1] - surface.leds[3 * i + 1];
		const b = leds[3 * i + 2] - surface.leds[3 * i + 2];
		if (r === 0 && g === 0 && b === 0) continue;
		const one = weightsOf(i);
		for (let t = 0; t < texels; t++) {
			const share = one[t] / all[t];
			colors[3 * t] += share * r;
			colors[3 * t + 1] += share * g;
			colors[3 * t + 2] += share * b;
		}
	}
	surface.leds.set(leds);
	for (let t = 0; t < texels; t++) {
		pixels[4 * t] = colors[3 * t];
		pixels[4 * t + 1] = colors[3 * t + 1];
		pixels[4 * t + 2] = colors[3 * t + 2];
	}
}

// ---------- drawing (WebGL) ----------

const BODY_VERTEX = `
attribute vec3 aPosition;
attribute vec3 aNormal;
attribute vec2 aPlace;
uniform mat4 uView;
varying vec3 vPosition;
varying vec3 vNormal;
varying vec2 vPlace;
void main() {
	vPosition = aPosition;
	vNormal = aNormal;
	vPlace = aPlace;
	gl_Position = uView * vec4(aPosition, 1.0);
}`;

// Paint shines by itself, as the LEDs do, with a little of the light to keep the shape visible. Black is bare tree.
// Half of what is behind shows through.
const BODY_FRAGMENT = `
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uPaint;
uniform vec3 uLight;
uniform vec4 uBrush;
varying vec3 vPosition;
varying vec3 vNormal;
varying vec2 vPlace;
void main() {
	float light = max(dot(normalize(vNormal), uLight), 0.0);
	vec3 paint = texture2D(uPaint, vPlace).rgb;
	float amount = max(paint.r, max(paint.g, paint.b));
	vec3 color = vec3(0.21, 0.28, 0.23) * (0.35 + 0.65 * light) * (1.0 - amount) + paint * (0.7 + 0.3 * light);
	float ring = uBrush.w > 0.0 ? 1.0 - smoothstep(0.001, 0.003, abs(distance(vPosition, uBrush.xyz) - uBrush.w)) : 0.0;
	gl_FragColor = vec4(mix(color, vec3(1.0), 0.7 * ring), 0.5 + 0.4 * ring);
}`;

// uSide: 1 for the LEDs on the side of the viewer, -1 for those on the far side; the others are put out of the view
const LED_VERTEX = `
attribute vec3 aPosition;
attribute vec3 aNormal;
attribute vec4 aColor;
uniform mat4 uView;
uniform vec3 uEye;
uniform float uSide;
uniform float uSize;
varying vec3 vColor;
void main() {
	vColor = aColor.rgb;
	bool here = dot(aNormal, uEye - aPosition) * uSide > 0.0;
	gl_Position = here ? uView * vec4(aPosition, 1.0) : vec4(2.0, 2.0, 2.0, 1.0);
	gl_PointSize = uSize / gl_Position.w;
}`;

// a grey bead when the LED is off; the dark rim keeps it visible on paint of its own color
const LED_FRAGMENT = `
precision mediump float;
varying vec3 vColor;
void main() {
	float r = 2.0 * distance(gl_PointCoord, vec2(0.5));
	if (r > 1.0) discard;
	float amount = max(vColor.r, max(vColor.g, vColor.b));
	vec3 color = vec3(0.45) * (1.0 - amount) + vColor;
	gl_FragColor = r > 0.7 ? vec4(0.0, 0.0, 0.0, 0.55) : vec4(color, 1.0);
}`;

let gl = null;
let body = null, beads = null;  // what is on the graphics card: programs and buffers of the surface and of the LEDs
let paintTexture = null;
let ledsChanged = true;         // the colors there are not the latest
let brushAt = null;             // where the ring of the brush is shown
let frameAsked = false;

function program(vertex, fragment) {
	const p = gl.createProgram();
	[[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]].forEach(function(part) {
		const shader = gl.createShader(part[0]);
		gl.shaderSource(shader, part[1]);
		gl.compileShader(shader);
		if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS) && !gl.isContextLost()) console.log(gl.getShaderInfoLog(shader));
		gl.attachShader(p, shader);
	});
	gl.linkProgram(p);
	const it = {program: p};
	['aPosition', 'aNormal', 'aPlace', 'aColor'].forEach(function(n) { it[n] = gl.getAttribLocation(p, n); });
	['uView', 'uPaint', 'uLight', 'uBrush', 'uEye', 'uSide', 'uSize'].forEach(function(n) { it[n] = gl.getUniformLocation(p, n); });
	return it;
}

function buffer(target, data, usage) {
	const b = gl.createBuffer();
	gl.bindBuffer(target, b);
	gl.bufferData(target, data, usage);
	return b;
}

// the programs and the texture; also after the browser has taken the graphics context away and given it back
function setUpGl() {
	body = program(BODY_VERTEX, BODY_FRAGMENT);
	beads = program(LED_VERTEX, LED_FRAGMENT);
	paintTexture = gl.createTexture();
	gl.bindTexture(gl.TEXTURE_2D, paintTexture);
	gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, TEX_W, TEX_H, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
	gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
	gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
	gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.REPEAT);
	gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
	gl.enable(gl.CULL_FACE);
	gl.enable(gl.BLEND);
	gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
	gl.clearColor(0, 0, 0, 1);
	if (model !== null) setUpMesh();
}

// the surface of the model, open at the foot, and the places of the LEDs
function setUpMesh() {
	const points = [], normals = [], places = [], triangles = [];
	for (let j = 0; j <= ROWS; j++) {
		for (let i = 0; i <= COLS; i++) {
			const a = i / COLS * 2 * Math.PI;
			const at = points.length / 3;
			points.push(model.radius[j] * Math.cos(a), model.radius[j] * Math.sin(a), j / ROWS);
			normals.push(...normalAt(model, j / ROWS, a));
			places.push(i / COLS, j / ROWS);
			if (j < ROWS && i < COLS) {
				const over = at + COLS + 1;
				triangles.push(at, at + 1, over, at + 1, over + 1, over);
			}
		}
	}
	body.points = buffer(gl.ARRAY_BUFFER, new Float32Array(points), gl.STATIC_DRAW);
	body.normals = buffer(gl.ARRAY_BUFFER, new Float32Array(normals), gl.STATIC_DRAW);
	body.places = buffer(gl.ARRAY_BUFFER, new Float32Array(places), gl.STATIC_DRAW);
	body.triangles = buffer(gl.ELEMENT_ARRAY_BUFFER, new Uint16Array(triangles), gl.STATIC_DRAW);
	body.count = triangles.length;

	beads.points = buffer(gl.ARRAY_BUFFER, model.leds, gl.STATIC_DRAW);
	beads.normals = buffer(gl.ARRAY_BUFFER, model.normals, gl.STATIC_DRAW);
	beads.colors = buffer(gl.ARRAY_BUFFER, new Uint8Array(4 * model.count), gl.DYNAMIC_DRAW);
	let area = 0;
	for (let j = 0; j < ROWS; j++) area += 2 * Math.PI * model.radius[j] / ROWS;
	beads.size = clamp(0.4 * Math.sqrt(area / model.count), 0.01, 0.026); // smaller when they are close together
	ledsChanged = true;
}

function attribute(location, buf, size, type, normalized) {
	gl.bindBuffer(gl.ARRAY_BUFFER, buf);
	gl.enableVertexAttribArray(location);
	gl.vertexAttribPointer(location, size, type, normalized, 0, 0);
}

function redraw() {
	if (frameAsked) return;
	frameAsked = true;
	window.requestAnimationFrame(draw);
}

function draw() {
	frameAsked = false;
	if (gl === null || gl.isContextLost()) return;
	const canvas = gl.canvas;
	const dense = Math.min(window.devicePixelRatio || 1, 2);
	view.width = Math.max(1, canvas.clientWidth);
	view.height = Math.max(1, canvas.clientHeight);
	const w = Math.round(view.width * dense), h = Math.round(view.height * dense);
	if (canvas.width !== w || canvas.height !== h) {
		canvas.width = w;
		canvas.height = h;
	}
	gl.viewport(0, 0, w, h);
	gl.clear(gl.COLOR_BUFFER_BIT);
	if (model === null) return;

	if (ledsChanged) {
		ledsChanged = false;
		const colors = new Uint8Array(4 * model.count);
		for (let i = 0; i < model.count; i++) for (let c = 0; c < 3; c++) colors[4 * i + c] = leds[3 * i + c];
		gl.bindBuffer(gl.ARRAY_BUFFER, beads.colors);
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, colors);
		paintSurface();
		gl.bindTexture(gl.TEXTURE_2D, paintTexture);
		gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, TEX_W, TEX_H, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array(texture.buffer));
	}

	const cam = camera(model);
	const near = cam.distance - 1.5 * cam.reach, far = cam.distance + 1.5 * cam.reach;
	const rows = [ // of the matrix: a direction, its scale and what is added
		[cam.right, 2 * cam.focal / view.width, 0],
		[cam.up, 2 * cam.focal / view.height, 0],
		[cam.forward, (far + near) / (far - near), -2 * far * near / (far - near)],
		[cam.forward, 1, 0]
	];
	const matrix = new Float32Array(16);
	rows.forEach(function(row, r) {
		let shift = row[2];
		for (let a = 0; a < 3; a++) {
			matrix[4 * a + r] = row[0][a] * row[1];
			shift -= row[0][a] * row[1] * cam.eye[a];
		}
		matrix[12 + r] = shift;
	});

	// The model is seen through, so it is drawn from the back to the front: the inside of the far wall, the LEDs there,
	// the near wall and its LEDs.
	drawBody(cam, matrix, gl.FRONT);
	drawBeads(cam, matrix, -1, dense);
	drawBody(cam, matrix, gl.BACK);
	drawBeads(cam, matrix, 1, dense);
}

// the surface without the side that is `hidden`
function drawBody(cam, matrix, hidden) {
	gl.cullFace(hidden);
	gl.useProgram(body.program);
	gl.uniformMatrix4fv(body.uView, false, matrix);
	// from the side of the viewer, above the left shoulder
	gl.uniform3fv(body.uLight, [0, 1, 2].map(function(a) {
		return -0.75 * cam.forward[a] + 0.45 * cam.up[a] - 0.48 * cam.right[a];
	}));
	gl.uniform4fv(body.uBrush, brushAt ? brushAt.concat(stroke !== null ? stroke.radius : brushRadius) : [0, 0, 0, 0]);
	gl.uniform1i(body.uPaint, 0);
	gl.bindTexture(gl.TEXTURE_2D, paintTexture);
	attribute(body.aPosition, body.points, 3, gl.FLOAT, false);
	attribute(body.aNormal, body.normals, 3, gl.FLOAT, false);
	attribute(body.aPlace, body.places, 2, gl.FLOAT, false);
	gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, body.triangles);
	gl.drawElements(gl.TRIANGLES, body.count, gl.UNSIGNED_SHORT, 0);
	[body.aPosition, body.aNormal, body.aPlace].forEach(function(l) { gl.disableVertexAttribArray(l); });
}

// the LEDs of one side, see LED_VERTEX
function drawBeads(cam, matrix, side, dense) {
	gl.useProgram(beads.program);
	gl.uniformMatrix4fv(beads.uView, false, matrix);
	gl.uniform3fv(beads.uEye, cam.eye);
	gl.uniform1f(beads.uSide, side);
	gl.uniform1f(beads.uSize, beads.size * cam.focal * dense);
	attribute(beads.aPosition, beads.points, 3, gl.FLOAT, false);
	attribute(beads.aNormal, beads.normals, 3, gl.FLOAT, false);
	attribute(beads.aColor, beads.colors, 4, gl.UNSIGNED_BYTE, true);
	gl.drawArrays(gl.POINTS, 0, model.count);
	[beads.aPosition, beads.aNormal, beads.aColor].forEach(function(l) { gl.disableVertexAttribArray(l); });
}

// ---------- the unit ----------

let socket = null;
let connected = false;
let paintId = null;          // id of the "paint" effect in the catalog of the firmware
let state = null;            // the latest state message; null from a disconnect to the first one after it
let firstState = true;       // the page has just been opened: the picture is put on the garland
let ready = false;           // the model and the picture are those of the unit
let needSync = true;         // the picture has to be read from the unit
let syncTurn = 0;            // number of the latest reading, an earlier one is out of date
let failure = '';            // why painting does not work, until the next successful reading
const unsent = new Set();    // LEDs whose colors the unit has not got yet
let sendTimer = null;

function send(msg) {
	if (connected && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(msg));
}

function markLed(i) {
	ledsChanged = true;
	unsent.add(i);
	if (sendTimer === null) sendTimer = window.setTimeout(sendColors, SEND_MS);
}

// The colors of the LEDs painted since the last message. A slow connection is not flooded: while it has not taken
// the previous message, the colors wait, and the latest of each LED goes.
function sendColors() {
	sendTimer = null;
	if (!connected || unsent.size === 0) return;
	if (socket.readyState === WebSocket.OPEN && socket.bufferedAmount === 0) sendSome();
	if (unsent.size > 0) sendTimer = window.setTimeout(sendColors, SEND_MS);
}

function sendSome() {
	const n = Math.min(unsent.size, SEND_LEDS);
	const msg = new Uint8Array(1 + PAINT_RECORD_SIZE * n);
	msg[0] = PAINT_MSG_TYPE;
	let at = 1;
	for (const i of unsent) {
		if (at >= msg.length) break;
		msg.set([i & 255, i >> 8, leds[3 * i], leds[3 * i + 1], leds[3 * i + 2]], at);
		at += PAINT_RECORD_SIZE;
		unsent.delete(i);
	}
	socket.send(msg);
}

// everything at once, whatever the connection: the page is about to be left or to read the picture anew
function sendRest() {
	if (connected && socket.readyState === WebSocket.OPEN) while (unsent.size > 0) sendSome();
}

// The page is about to be left, or its timers to be slowed down: the paint does not flow any longer but is at once
// where it was going.
function finish() {
	if (stroke !== null) endStroke();
	flow(Infinity);
	sendRest();
}

function fetchBytes(url) {
	return fetch(url, {cache: 'no-store'}).then(function(r) {
		if (r.status === 204) return null; // nothing has been painted yet
		if (!r.ok) throw new Error(url + ': ' + r.status);
		return r.arrayBuffer();
	});
}

// Reads the picture, and the map if there is no model yet. The unit has the only true picture: it may have been
// painted from another device, or lost in a restart.
function sync() {
	const turn = ++syncTurn;
	needSync = false;
	ready = false;
	(model !== null ? Promise.resolve() : fetchBytes('/api/ledmap').then(function(bytes) {
		const map = bytes && parseMap(bytes);
		if (turn !== syncTurn) return;
		if (!map) throw new Error('not a map');
		model = buildModel(map);
		leds = new Uint8Array(3 * model.count);
		dry = new Float64Array(3 * model.count);
		setUpSurface();
		if (!gl.isContextLost()) setUpMesh();
	})).then(function() {
		return turn === syncTurn ? fetchBytes('/api/paint') : null;
	}).then(function(bytes) {
		if (turn !== syncTurn) return;
		const picture = new Uint8Array(bytes || 3 * model.count);
		if (picture.length !== leds.length) throw new Error('picture of ' + picture.length + ' bytes');
		leds.set(picture);
		dry.set(picture);
		ledsChanged = true;
		ready = true;
		failure = '';
		refresh();
	}).catch(function(err) {
		console.log('Sync error: ' + err);
		if (turn === syncTurn) needSync = true; // tried again when the next state comes
	});
}

// nothing is painted until the picture has been read anew
function dropPicture() {
	syncTurn++;
	ready = false;
	needSync = true;
	unsent.clear();
}

function onState(s) {
	state = s;
	if (!s.mapUsable) {
		dropPicture();
		model = null; // the next map may be another one
	} else if (needSync) {
		sync();
	}
	// opening the page is choosing the effect, but a capture of the map is not interrupted unasked
	if (firstState && s.mapUsable && !s.mapping && s.anim !== paintId) showOnGarland();
	firstState = false;
	refresh();
}

function showOnGarland() { send({cmd: 'set', anim: paintId}); }

function canPaint() { return connected && ready && state !== null && state.anim === paintId; }

// the note over the model and what can be pressed now
function refresh() {
	let text = '', offer = false;
	if (gl === null) text = tr('The browser does not support WebGL: the model cannot be shown.', 'Браузер не поддерживает WebGL: модель не показать.');
	else if (!connected || state === null) text = failure || tr('Connecting...', 'Соединение...');
	else if (state.ledsOk === false) text = tr('The strip does not work: there is not enough memory for so many LEDs.', 'Лента не работает: не хватает памяти на столько светодиодов.');
	else if (!state.mapUsable) text = tr('Painting needs the 3D map of the garland, which the Liana Mapper app makes.', 'Для рисования нужна 3D-карта гирлянды: её снимает приложение Liana Mapper.');
	else if (failure) text = failure;
	else if (!ready) text = tr('Loading the model...', 'Загрузка модели...');
	else if (state.anim !== paintId) {
		text = state.mapping ? tr('The garland is being mapped, the picture will stop that.', 'Идёт съёмка карты гирлянды, рисунок прервёт её.')
			: state.on ? tr('Another effect is on the tree now.', 'На ёлке сейчас другой эффект.') : tr('The garland is off.', 'Гирлянда выключена.');
		offer = true;
	}
	byId('note').style.display = text ? '' : 'none';
	byId('noteText').textContent = text;
	byId('show').style.display = offer ? '' : 'none';
	byId('clear').disabled = !canPaint();
	if (!canPaint()) dryAll();
	redraw();
}

function connect() {
	socket = new WebSocket(WS_URL, ['arduino']);
	socket.onopen = function() {
		connected = true;
		failure = '';
		send({cmd: 'info'});
		refresh();
	};
	socket.onmessage = function(e) {
		let msg;
		try { msg = JSON.parse(e.data); } catch (err) { return; }
		if (msg.type === 'state') {
			onState(msg);
		} else if (msg.type === 'paint' && msg.error) {
			// what is on the screen is not on the garland: back to what is
			dropPicture();
			failure = msg.error === 'memory' ? tr('The unit has not enough memory for the picture.', 'Модулю не хватает памяти для рисунка.') : tr('The unit did not accept the picture.', 'Модуль не принял рисунок.');
			refresh();
		}
	};
	socket.onclose = function() {
		connected = false;
		state = null;
		dropPicture(); // what was on its way may not have come
		failure = tr('No connection, retrying...', 'Нет соединения, повтор...');
		refresh();
		window.setTimeout(connect, 1000);
	};
}

function loadCatalog() {
	fetch('/api/catalog', {cache: 'no-cache'}).then(function(r) {
		if (!r.ok) throw new Error(r.status);
		return r.json();
	}).then(function(cat) {
		const effect = cat.effects.find(function(e) { return e.kind === 'paint'; });
		if (!effect) {
			failure = tr('The unit does not support painting: update its firmware.', 'Модуль не поддерживает рисование: обновите его прошивку.');
			refresh();
			return;
		}
		paintId = effect.id;
		connect();
		window.setInterval(function() { send({cmd: 'info'}); }, INFO_MS);
	}).catch(function(err) {
		console.log('Catalog error: ' + err);
		failure = tr('The unit does not answer, retrying...', 'Нет связи с модулем, повтор...');
		refresh();
		window.setTimeout(loadCatalog, 2000);
	});
}

// ---------- the hand ----------

let brushColor = [255, 0, 0];
let brushRadius = BRUSHES[0][0];
let pointer = null;          // id of the pointer (finger, mouse) that is down on the model
let lastX = 0, lastY = 0;    // where the pointer was last seen on the model
let arrow = null;            // the arrow button that is held down: {pointer: its id}

function place(e) {
	const box = gl.canvas.getBoundingClientRect();
	return [e.clientX - box.left, e.clientY - box.top];
}

// the brush goes from the last place to (x, y) by steps short enough to leave no gaps
function paintTo(x, y) {
	const cam = camera(model);
	const step = Math.max(1, stroke.radius / 4 * cam.focal / cam.distance);
	const n = Math.max(1, Math.ceil(Math.hypot(x - lastX, y - lastY) / step));
	for (let k = 1; k <= n; k++) {
		brushAt = pick(model, lastX + (x - lastX) * k / n, lastY + (y - lastY) * k / n);
		if (brushAt) dab(brushAt);
	}
}

function onDown(e) {
	if (pointer !== null || model === null || (e.pointerType === 'mouse' && e.button !== 0)) return;
	if (!canPaint()) return;
	pointer = e.pointerId;
	try { gl.canvas.setPointerCapture(pointer); } catch (err) { /* the pointer is gone already */ }
	e.preventDefault();
	const at = place(e);
	lastX = at[0];
	lastY = at[1];
	beginStroke(brushColor, brushRadius);
	paintTo(lastX, lastY);
	redraw();
}

function onMove(e) {
	const at = place(e);
	if (pointer === null) {
		if (e.pointerType !== 'mouse') return;
		brushAt = canPaint() ? pick(model, at[0], at[1]) : null; // a mouse shows where the brush would go
	} else {
		if (e.pointerId !== pointer || model === null) return;
		if (stroke !== null) paintTo(at[0], at[1]);
	}
	lastX = at[0];
	lastY = at[1];
	redraw();
}

function onUp(e) {
	if (e.pointerId !== pointer) return;
	pointer = null;
	if (stroke !== null) endStroke();
	if (e.pointerType !== 'mouse') brushAt = null;
	redraw();
}

function turnTo(degrees) {
	view.turn = degrees > 180 ? degrees - 360 : degrees < -180 ? degrees + 360 : degrees;
	byId('angle').value = view.turn;
	// the model moves under a brush that stays where it is
	if (stroke !== null) paintTo(lastX, lastY);
	else if (brushAt !== null) brushAt = pick(model, lastX, lastY);
	redraw();
}

// how far a held arrow has turned the model in t seconds
function turnedIn(t) {
	return t < TURN_RAMP ? TURN_SPEED * t * t / (2 * TURN_RAMP) : TURN_SPEED * (t - TURN_RAMP / 2);
}

function onArrowDown(e, way) {
	if (arrow !== null || (e.pointerType === 'mouse' && e.button !== 0)) return;
	const held = arrow = {pointer: e.pointerId};
	try { e.currentTarget.setPointerCapture(e.pointerId); } catch (err) { /* the pointer is gone already */ }
	const since = performance.now();
	let done = 0;
	function step(now) {
		if (arrow !== held) return;
		const turned = turnedIn(Math.max(0, now - since) / 1000);
		turnTo(view.turn + way * (turned - done));
		done = turned;
		window.requestAnimationFrame(step);
	}
	window.requestAnimationFrame(step);
}

function onArrowUp(e) {
	if (arrow !== null && e.pointerId === arrow.pointer) arrow = null;
}

// puts a button that is one choice of several, named `name`, into the box; the first one is chosen
function addChoice(box, name, choose) {
	const b = document.createElement('button');
	b.type = 'button';
	b.title = name;
	b.setAttribute('role', 'radio');
	b.setAttribute('aria-label', name);
	function take() {
		box.querySelectorAll('button').forEach(function(other) { other.setAttribute('aria-checked', other === b); });
		choose();
	}
	b.addEventListener('click', take);
	box.appendChild(b);
	if (box.children.length === 1) take(); else b.setAttribute('aria-checked', false);
	return b;
}

function clearPicture() {
	if (!window.confirm(tr('Wipe off the whole picture?', 'Стереть весь рисунок?'))) return;
	if (!canPaint()) return; // the question may have been open for long
	dryAll();
	unsent.clear();
	leds.fill(0);
	dry.fill(0);
	ledsChanged = true;
	send({cmd: 'paint', op: 'clear'});
	redraw();
}

function start() {
	PALETTE.forEach(function(entry) {
		const b = addChoice(byId('colors'), entry[1], function() {
			brushColor = [1, 3, 5].map(function(at) { return parseInt(entry[0].slice(at, at + 2), 16); });
		});
		if (entry[0] === '#000000') b.className = 'wipe'; else b.style.background = entry[0];
	});
	BRUSHES.forEach(function(entry) {
		const b = addChoice(byId('brushes'), entry[1], function() { brushRadius = entry[0]; });
		b.innerHTML = '<svg viewBox="-5 -5 10 10"><circle r="' + 22 * entry[0] + '"/></svg>';
	});
	byId('angle').addEventListener('input', function() { turnTo(Number(this.value)); });
	[['left', -1], ['right', 1]].forEach(function(entry) {
		const b = byId(entry[0]);
		b.addEventListener('pointerdown', function(e) { onArrowDown(e, entry[1]); });
		['pointerup', 'pointercancel', 'lostpointercapture'].forEach(function(n) { b.addEventListener(n, onArrowUp); });
		b.addEventListener('contextmenu', function(e) { e.preventDefault(); }); // a finger held on a Windows screen
	});
	byId('clear').addEventListener('click', clearPicture);
	byId('show').addEventListener('click', showOnGarland);

	const canvas = byId('scene');
	gl = canvas.getContext('webgl', {alpha: false, depth: false});
	refresh();
	if (gl === null) return;
	setUpGl();
	canvas.addEventListener('webglcontextlost', function(e) { e.preventDefault(); });
	canvas.addEventListener('webglcontextrestored', function() {
		setUpGl();
		redraw();
	});
	canvas.addEventListener('pointerdown', onDown);
	canvas.addEventListener('pointermove', onMove);
	canvas.addEventListener('pointerup', onUp);
	canvas.addEventListener('pointercancel', onUp);
	canvas.addEventListener('lostpointercapture', onUp);
	canvas.addEventListener('pointerleave', function() {
		if (pointer !== null) return;
		brushAt = null;
		redraw();
	});
	window.addEventListener('resize', redraw);
	window.addEventListener('pagehide', finish);
	document.addEventListener('visibilitychange', function() {
		if (document.visibilityState === 'hidden') {
			arrow = null;
			finish();
		} else if (connected) {
			// The picture may have been painted from another device meanwhile. It is read when the answer to
			// this comes: by then the unit has taken everything sent from here.
			sendRest();
			dropPicture();
			send({cmd: 'info'});
			refresh();
		}
	});
	loadCatalog();
}

document.addEventListener('DOMContentLoaded', start);
