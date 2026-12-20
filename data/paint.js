// Liana painting page: a 3D model of the garland, made of the stored LED map, that is painted with a brush.
// What is painted goes to the unit at once and is shown by the "paint" effect (docs/mapping.md, section 9.5).
//
// The model is a body of revolution about the axis of the map. Everything below is in its units: the model is
// 1 high, z goes from 0 at the foot to 1 at the top, x and y are 0 on the axis; x grows to the right of a viewer
// at the front and y away from that viewer, as in the map.
// The paint lies on the surface: in a texture (azimuth across, height up) for the screen, and on every LED for the
// garland. A LED belongs to the point of the surface at its height and azimuth, however deep in the branches it
// sits, and is drawn there. The brush treats the texture and the LEDs alike.

const WS_URL = 'ws://' + location.hostname + ':81/';
const INFO_MS = 5000;        // the state is asked for this often; at night that also keeps the picture on the garland
const SEND_MS = 50;          // at most one message with colors in this time...
const SEND_LEDS = 100;       // ...with at most this many LEDs: it fits one TCP segment of an ESP8266 (536 bytes)
const PAINT_MSG_TYPE = 0x50; // src/paint.h
const PAINT_RECORD_SIZE = 5;

const BRUSH_RADIUS = 0.05;   // the brush is 10% of the height of the model across
const BRUSH_CORE = 0.5;      // part of the radius where the paint replaces what was there; farther out they mix

const PALETTE = [
	['#FF0000', 'Красный'], ['#FF5000', 'Оранжевый'], ['#FFA000', 'Янтарный'], ['#FFFF00', 'Жёлтый'],
	['#80FF00', 'Салатовый'], ['#00FF00', 'Зелёный'], ['#00FF80', 'Мятный'], ['#00FFFF', 'Голубой'],
	['#0080FF', 'Лазурный'], ['#0000FF', 'Синий'], ['#8000FF', 'Фиолетовый'], ['#FF00FF', 'Пурпурный'],
	['#FF0080', 'Малиновый'], ['#FFB060', 'Тёплый белый'], ['#FFFFFF', 'Белый'], ['#000000', 'Чёрный: стереть']
];

const ROWS = 128;            // the radius of the model is tabulated at ROWS + 1 heights
const COLS = 64;             // sides of the mesh
const TEX_W = 512;           // the texture with the paint; both sizes are powers of two, it wraps round the model
const TEX_H = 256;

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

	const built = {count: map.count, radius: radius, widest: widest, leds: new Float32Array(3 * map.count)};
	for (let i = 0; i < map.count; i++) {
		const z = clamp((map.pos[3 * i + 2] - foot) / unit, 0, 1);
		const az = Math.atan2(map.pos[3 * i + 1], map.pos[3 * i]);
		const r = radiusAt(built, z);
		built.leds[3 * i] = r * Math.cos(az);
		built.leds[3 * i + 1] = r * Math.sin(az);
		built.leds[3 * i + 2] = z;
	}
	return built;
}

function radiusAt(m, z) {
	const at = clamp(z, 0, 1) * ROWS;
	const j = Math.min(ROWS - 1, Math.floor(at));
	return m.radius[j] + (m.radius[j + 1] - m.radius[j]) * (at - j);
}

// ---------- the view ----------

const view = {yaw: 0, pitch: 12 * Math.PI / 180, width: 1, height: 1}; // yaw 0: from the front; size in CSS pixels
const PITCH_MIN = -15 * Math.PI / 180;
const PITCH_MAX = 80 * Math.PI / 180;

// the eye, the directions of the screen and the focal length (pixels) for the model in the view
function camera(m) {
	const reach = Math.hypot(0.5, m.widest);
	const distance = 4 * reach;
	const az = view.yaw - Math.PI / 2;
	const ca = Math.cos(az), sa = Math.sin(az), cp = Math.cos(view.pitch), sp = Math.sin(view.pitch);
	return {
		reach: reach,
		distance: distance,
		eye: [distance * cp * ca, distance * cp * sa, 0.5 + distance * sp],
		forward: [-cp * ca, -cp * sa, -sp],
		right: [-sa, ca, 0],
		up: [-sp * ca, -sp * sa, cp],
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
const texture = new Uint8Array(4 * TEX_W * TEX_H);     // and the same paint on the surface: r, g, b, - of a texel
let textureFrom = 0, textureTo = TEX_H;                // rows that the graphics card has not got yet

// The stroke that is being painted, from the touch of the brush to its lift. A place takes the paint of a stroke
// once, as much as the middle of the brush has come near it: however slowly or often it goes over the same place,
// a stroke keeps its soft edge. So the mix is always made of the colors before the stroke and its cover.
let stroke = null;

function beginStroke(color) {
	stroke = {
		color: color,
		texture: texture.slice(),
		textureCover: new Float32Array(TEX_W * TEX_H),
		leds: leds.slice(),
		ledCover: new Float32Array(leds.length / 3)
	};
}

// how much of the paint the brush leaves at a distance from its middle, given squared: 1 is nothing but paint
function brushCover(d2) {
	const t = Math.sqrt(d2) / BRUSH_RADIUS;
	if (t <= BRUSH_CORE) return 1;
	if (t >= 1) return 0;
	const k = (1 - t) / (1 - BRUSH_CORE);
	return k * k * (3 - 2 * k);
}

function mix(before, color, cover) { return Math.round(before + (color - before) * cover); }

// the brush at a point of the surface
function dab(point) {
	const R2 = BRUSH_RADIUS * BRUSH_RADIUS;
	const color = stroke.color;

	for (let i = 0; i < model.count; i++) {
		const dx = model.leds[3 * i] - point[0], dy = model.leds[3 * i + 1] - point[1], dz = model.leds[3 * i + 2] - point[2];
		const d2 = dx * dx + dy * dy + dz * dz;
		if (d2 >= R2) continue;
		const cover = brushCover(d2);
		if (cover <= stroke.ledCover[i]) continue;
		stroke.ledCover[i] = cover;
		for (let c = 0; c < 3; c++) leds[3 * i + c] = mix(stroke.leds[3 * i + c], color[c], cover);
		markLed(i);
	}

	const pr = Math.hypot(point[0], point[1]);
	const pu = Math.atan2(point[1], point[0]) / (2 * Math.PI) * TEX_W;
	const from = Math.max(0, Math.ceil((point[2] - BRUSH_RADIUS) * TEX_H - 0.5));
	const to = Math.min(TEX_H - 1, Math.floor((point[2] + BRUSH_RADIUS) * TEX_H - 0.5));
	for (let j = from; j <= to; j++) {
		const z = (j + 0.5) / TEX_H;
		const r = radiusAt(model, z);
		const flat = r * r + pr * pr + (z - point[2]) * (z - point[2]); // d2 = flat - around * cos(angle between)
		const around = 2 * r * pr;
		if (flat - around >= R2) continue;
		let reach = TEX_W / 2; // columns to either side
		if (flat + around > R2) reach = Math.acos(clamp((flat - R2) / around, -1, 1)) / (2 * Math.PI) * TEX_W;
		const first = Math.ceil(pu - reach - 0.5);
		const last = Math.min(Math.floor(pu + reach - 0.5), first + TEX_W - 1);
		for (let i = first; i <= last; i++) {
			const at = j * TEX_W + ((i % TEX_W) + TEX_W) % TEX_W;
			const cover = brushCover(Math.max(0, flat - around * Math.cos((i + 0.5 - pu) / TEX_W * 2 * Math.PI)));
			if (cover <= stroke.textureCover[at]) continue;
			stroke.textureCover[at] = cover;
			for (let c = 0; c < 3; c++) texture[4 * at + c] = mix(stroke.texture[4 * at + c], color[c], cover);
		}
	}
	textureFrom = Math.min(textureFrom, from);
	textureTo = Math.max(textureTo, to + 1);
}

// Paints the surface by the colors of the LEDs: the unit keeps only those. Every place gets the mean of the LEDs,
// the nearest ones counting most; worked out on a coarse grid and spread evenly between its nodes.
function paintByLeds() {
	const W = 64, H = 48;
	const near = 0.02 * 0.02;
	texture.fill(0);
	textureFrom = 0;
	textureTo = TEX_H;
	if (!leds.some(function(v) { return v !== 0; })) return;

	const grid = new Float32Array(3 * W * (H + 1));
	for (let j = 0; j <= H; j++) {
		const r = radiusAt(model, j / H);
		for (let i = 0; i < W; i++) {
			const x = r * Math.cos(i / W * 2 * Math.PI), y = r * Math.sin(i / W * 2 * Math.PI);
			let sum = 0, red = 0, green = 0, blue = 0;
			for (let n = 0; n < model.count; n++) {
				const dx = model.leds[3 * n] - x, dy = model.leds[3 * n + 1] - y, dz = model.leds[3 * n + 2] - j / H;
				const d = dx * dx + dy * dy + dz * dz + near;
				const w = 1 / (d * d);
				sum += w;
				red += w * leds[3 * n];
				green += w * leds[3 * n + 1];
				blue += w * leds[3 * n + 2];
			}
			const at = 3 * (j * W + i);
			grid[at] = red / sum;
			grid[at + 1] = green / sum;
			grid[at + 2] = blue / sum;
		}
	}
	for (let j = 0; j < TEX_H; j++) {
		const y = (j + 0.5) / TEX_H * H, y0 = Math.floor(y), ty = y - y0;
		for (let i = 0; i < TEX_W; i++) {
			const x = (i + 0.5) / TEX_W * W, x0 = Math.floor(x), tx = x - x0, x1 = (x0 + 1) % W;
			for (let c = 0; c < 3; c++) {
				const low = grid[3 * (y0 * W + x0) + c] * (1 - tx) + grid[3 * (y0 * W + x1) + c] * tx;
				const high = grid[3 * ((y0 + 1) * W + x0) + c] * (1 - tx) + grid[3 * ((y0 + 1) * W + x1) + c] * tx;
				texture[4 * (j * TEX_W + i) + c] = low * (1 - ty) + high * ty;
			}
		}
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
	gl_FragColor = vec4(mix(color, vec3(1.0), 0.7 * ring), 1.0);
}`;

const LED_VERTEX = `
attribute vec3 aPosition;
attribute vec4 aColor;
uniform mat4 uView;
uniform float uSize;
varying vec3 vColor;
void main() {
	vColor = aColor.rgb;
	gl_Position = uView * vec4(aPosition, 1.0);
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
let ledsChanged = true;         // the colors of the LEDs there are not the latest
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
	['uView', 'uPaint', 'uLight', 'uBrush', 'uSize'].forEach(function(n) { it[n] = gl.getUniformLocation(p, n); });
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
	gl.enable(gl.DEPTH_TEST);
	gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
	gl.clearColor(0, 0, 0, 1);
	textureFrom = 0;
	textureTo = TEX_H;
	if (model !== null) setUpMesh();
}

// the surface of the model and the places of the LEDs
function setUpMesh() {
	const points = [], normals = [], places = [], triangles = [];
	function add(x, y, z, nx, ny, nz, u, v) {
		points.push(x, y, z);
		normals.push(nx, ny, nz);
		places.push(u, v);
		return points.length / 3 - 1;
	}
	for (let j = 0; j <= ROWS; j++) {
		const below = Math.max(0, j - 1), above = Math.min(ROWS, j + 1);
		const slope = (model.radius[above] - model.radius[below]) * ROWS / (above - below);
		const n = 1 / Math.hypot(1, slope);
		for (let i = 0; i <= COLS; i++) {
			const a = i / COLS * 2 * Math.PI;
			const at = add(model.radius[j] * Math.cos(a), model.radius[j] * Math.sin(a), j / ROWS,
				n * Math.cos(a), n * Math.sin(a), -n * slope, i / COLS, j / ROWS);
			if (j < ROWS && i < COLS) {
				const over = at + COLS + 1;
				triangles.push(at, at + 1, over, at + 1, over + 1, over);
			}
		}
	}
	for (let i = 0; i < COLS; i++) { // the foot
		const a = i / COLS * 2 * Math.PI, b = (i + 1) / COLS * 2 * Math.PI, r = model.radius[0];
		triangles.push(add(0, 0, 0, 0, 0, -1, (i + 0.5) / COLS, 0),
			add(r * Math.cos(b), r * Math.sin(b), 0, 0, 0, -1, (i + 1) / COLS, 0),
			add(r * Math.cos(a), r * Math.sin(a), 0, 0, 0, -1, i / COLS, 0));
	}
	body.points = buffer(gl.ARRAY_BUFFER, new Float32Array(points), gl.STATIC_DRAW);
	body.normals = buffer(gl.ARRAY_BUFFER, new Float32Array(normals), gl.STATIC_DRAW);
	body.places = buffer(gl.ARRAY_BUFFER, new Float32Array(places), gl.STATIC_DRAW);
	body.triangles = buffer(gl.ELEMENT_ARRAY_BUFFER, new Uint16Array(triangles), gl.STATIC_DRAW);
	body.count = triangles.length;

	const lifted = model.leds.slice(); // off the surface, or half of every bead would be under it
	for (let i = 0; i < model.count; i++) {
		const r = Math.hypot(lifted[3 * i], lifted[3 * i + 1]) || 1;
		lifted[3 * i] += 0.006 * lifted[3 * i] / r;
		lifted[3 * i + 1] += 0.006 * lifted[3 * i + 1] / r;
	}
	beads.points = buffer(gl.ARRAY_BUFFER, lifted, gl.STATIC_DRAW);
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
	gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);
	if (model === null) return;

	if (textureFrom < textureTo) {
		gl.bindTexture(gl.TEXTURE_2D, paintTexture);
		gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, textureFrom, TEX_W, textureTo - textureFrom, gl.RGBA, gl.UNSIGNED_BYTE,
			texture.subarray(4 * TEX_W * textureFrom, 4 * TEX_W * textureTo));
		textureFrom = TEX_H;
		textureTo = 0;
	}
	if (ledsChanged) {
		ledsChanged = false;
		const colors = new Uint8Array(4 * model.count);
		for (let i = 0; i < model.count; i++) for (let c = 0; c < 3; c++) colors[4 * i + c] = leds[3 * i + c];
		gl.bindBuffer(gl.ARRAY_BUFFER, beads.colors);
		gl.bufferSubData(gl.ARRAY_BUFFER, 0, colors);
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

	gl.disable(gl.BLEND);
	gl.useProgram(body.program);
	gl.uniformMatrix4fv(body.uView, false, matrix);
	// from the side of the viewer, above the left shoulder
	gl.uniform3fv(body.uLight, [0, 1, 2].map(function(a) {
		return -0.75 * cam.forward[a] + 0.45 * cam.up[a] - 0.48 * cam.right[a];
	}));
	gl.uniform4fv(body.uBrush, brushAt ? brushAt.concat(BRUSH_RADIUS) : [0, 0, 0, 0]);
	gl.uniform1i(body.uPaint, 0);
	gl.bindTexture(gl.TEXTURE_2D, paintTexture);
	attribute(body.aPosition, body.points, 3, gl.FLOAT, false);
	attribute(body.aNormal, body.normals, 3, gl.FLOAT, false);
	attribute(body.aPlace, body.places, 2, gl.FLOAT, false);
	gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, body.triangles);
	gl.drawElements(gl.TRIANGLES, body.count, gl.UNSIGNED_SHORT, 0);
	[body.aPosition, body.aNormal, body.aPlace].forEach(function(l) { gl.disableVertexAttribArray(l); });

	gl.enable(gl.BLEND);
	gl.useProgram(beads.program);
	gl.uniformMatrix4fv(beads.uView, false, matrix);
	gl.uniform1f(beads.uSize, beads.size * cam.focal * dense);
	attribute(beads.aPosition, beads.points, 3, gl.FLOAT, false);
	attribute(beads.aColor, beads.colors, 4, gl.UNSIGNED_BYTE, true);
	gl.drawArrays(gl.POINTS, 0, model.count);
	[beads.aPosition, beads.aColor].forEach(function(l) { gl.disableVertexAttribArray(l); });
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
		paintByLeds();
		if (!gl.isContextLost()) setUpMesh();
	})).then(function() {
		return turn === syncTurn ? fetchBytes('/api/paint') : null;
	}).then(function(bytes) {
		if (turn !== syncTurn) return;
		const picture = new Uint8Array(bytes || 3 * model.count);
		if (picture.length !== leds.length) throw new Error('picture of ' + picture.length + ' bytes');
		// the same picture stays as it was painted: the unit does not know what is between the LEDs
		if (picture.some(function(v, i) { return v !== leds[i]; })) {
			leds.set(picture);
			paintByLeds();
			ledsChanged = true;
		}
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
	if (gl === null) text = 'Браузер не поддерживает WebGL: модель не показать.';
	else if (!connected || state === null) text = failure || 'Соединение...';
	else if (state.ledsOk === false) text = 'Лента не работает: не хватает памяти на столько светодиодов.';
	else if (!state.mapUsable) text = 'Для рисования нужна 3D-карта гирлянды: её снимает приложение Liana Mapper.';
	else if (failure) text = failure;
	else if (!ready) text = 'Загрузка модели...';
	else if (state.anim !== paintId) {
		text = state.mapping ? 'Идёт съёмка карты гирлянды, рисунок прервёт её.'
			: state.on ? 'На ёлке сейчас другой эффект.' : 'Гирлянда выключена.';
		offer = true;
	}
	byId('note').style.display = text ? '' : 'none';
	byId('noteText').textContent = text;
	byId('show').style.display = offer ? '' : 'none';
	byId('clear').disabled = !canPaint();
	if (!canPaint()) stroke = null;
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
			failure = msg.error === 'memory' ? 'Модулю не хватает памяти для рисунка.' : 'Модуль не принял рисунок.';
			refresh();
		}
	};
	socket.onclose = function() {
		connected = false;
		state = null;
		dropPicture(); // what was on its way may not have come
		failure = 'Нет соединения, повтор...';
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
			failure = 'Модуль не поддерживает рисование: обновите его прошивку.';
			refresh();
			return;
		}
		paintId = effect.id;
		connect();
		window.setInterval(function() { send({cmd: 'info'}); }, INFO_MS);
	}).catch(function(err) {
		console.log('Catalog error: ' + err);
		failure = 'Нет связи с модулем, повтор...';
		refresh();
		window.setTimeout(loadCatalog, 2000);
	});
}

// ---------- the hand ----------

let painting = true;         // the mode: the brush, or turning the model
let brushColor = [255, 0, 0];
let pointer = null;          // id of the pointer (finger, mouse) that is down on the model
let lastX = 0, lastY = 0;

function place(e) {
	const box = gl.canvas.getBoundingClientRect();
	return [e.clientX - box.left, e.clientY - box.top];
}

// the brush goes from the last place to (x, y) by steps short enough to leave no gaps
function paintTo(x, y) {
	const cam = camera(model);
	const step = Math.max(1, BRUSH_RADIUS / 4 * cam.focal / cam.distance);
	const n = Math.max(1, Math.ceil(Math.hypot(x - lastX, y - lastY) / step));
	for (let k = 1; k <= n; k++) {
		brushAt = pick(model, lastX + (x - lastX) * k / n, lastY + (y - lastY) * k / n);
		if (brushAt) dab(brushAt);
	}
}

function onDown(e) {
	if (pointer !== null || model === null || (e.pointerType === 'mouse' && e.button !== 0)) return;
	if (painting && !canPaint()) return;
	pointer = e.pointerId;
	try { gl.canvas.setPointerCapture(pointer); } catch (err) { /* the pointer is gone already */ }
	e.preventDefault();
	const at = place(e);
	lastX = at[0];
	lastY = at[1];
	if (painting) {
		beginStroke(brushColor);
		paintTo(lastX, lastY);
	}
	redraw();
}

function onMove(e) {
	const at = place(e);
	if (pointer === null) {
		// a mouse shows where the brush would go
		if (e.pointerType === 'mouse' && painting) {
			brushAt = canPaint() ? pick(model, at[0], at[1]) : null;
			redraw();
		}
		return;
	}
	if (e.pointerId !== pointer || model === null) return;
	if (!painting) {
		// the near side follows the finger; half a turn across the view
		const turn = Math.PI / Math.min(view.width, view.height);
		view.yaw -= (at[0] - lastX) * turn;
		view.pitch = clamp(view.pitch + (at[1] - lastY) * turn, PITCH_MIN, PITCH_MAX);
	} else if (stroke !== null) {
		paintTo(at[0], at[1]);
	}
	lastX = at[0];
	lastY = at[1];
	redraw();
}

function onUp(e) {
	if (e.pointerId !== pointer) return;
	pointer = null;
	stroke = null;
	if (e.pointerType !== 'mouse') brushAt = null;
	redraw();
}

function setMode(paint) {
	painting = paint;
	stroke = null;
	brushAt = null;
	byId('paint').setAttribute('aria-pressed', paint);
	byId('turn').setAttribute('aria-pressed', !paint);
	byId('scene').className = paint ? '' : 'turn';
	redraw();
}

function pickColor(button, hex) {
	byId('colors').querySelectorAll('button').forEach(function(b) { b.setAttribute('aria-checked', b === button); });
	brushColor = [1, 3, 5].map(function(at) { return parseInt(hex.slice(at, at + 2), 16); });
}

function clearPicture() {
	if (!window.confirm('Стереть весь рисунок?')) return;
	if (!canPaint()) return; // the question may have been open for long
	unsent.clear();
	leds.fill(0);
	ledsChanged = true;
	paintByLeds();
	send({cmd: 'paint', op: 'clear'});
	redraw();
}

function start() {
	PALETTE.forEach(function(entry, i) {
		const b = document.createElement('button');
		b.type = 'button';
		b.title = entry[1];
		b.setAttribute('role', 'radio');
		b.setAttribute('aria-label', entry[1]);
		if (entry[0] === '#000000') b.className = 'wipe'; else b.style.background = entry[0];
		b.addEventListener('click', function() {
			pickColor(b, entry[0]);
			setMode(true); // a color is picked to paint with it
		});
		byId('colors').appendChild(b);
		if (i === 0) pickColor(b, entry[0]);
	});
	byId('turn').addEventListener('click', function() { setMode(false); });
	byId('paint').addEventListener('click', function() { setMode(true); });
	byId('clear').addEventListener('click', clearPicture);
	byId('show').addEventListener('click', showOnGarland);

	const canvas = byId('scene');
	gl = canvas.getContext('webgl', {alpha: false});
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
	window.addEventListener('pagehide', sendRest);
	document.addEventListener('visibilitychange', function() {
		if (document.visibilityState === 'hidden') {
			sendRest();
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
