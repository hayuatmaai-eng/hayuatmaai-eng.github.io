// Gaze Tracker core: feature extraction, ridge regression with cross-validation,
// smoothing. Pure functions only (no DOM) so they can be unit-tested in Node.

// MediaPipe Face Mesh indices. Eye corners are listed image-left -> image-right
// so both eyes share the same horizontal sign convention.
export const EYES = {
  right: { l: 33, r: 133, up: 159, lo: 145 },   // subject's right eye (image left)
  left:  { l: 362, r: 263, up: 386, lo: 374 },  // subject's left eye (image right)
};
const IRIS_A = [468, 469, 470, 471, 472];
const IRIS_B = [473, 474, 475, 476, 477];
const NOSE_TIP = 1;

function centroid(lm, idx, vw, vh) {
  let x = 0, y = 0;
  for (const i of idx) { x += lm[i].x * vw; y += lm[i].y * vh; }
  return [x / idx.length, y / idx.length];
}

function eyeFrame(lm, e, iris, vw, vh) {
  const P = (i) => [lm[i].x * vw, lm[i].y * vh];
  const a = P(e.l), b = P(e.r);
  let ux = b[0] - a[0], uy = b[1] - a[1];
  const w = Math.hypot(ux, uy) || 1;
  ux /= w; uy /= w;
  const nx = -uy, ny = ux;                 // perpendicular, points "down" in image
  const cx = (a[0] + b[0]) / 2, cy = (a[1] + b[1]) / 2;
  const dx = iris[0] - cx, dy = iris[1] - cy;
  const up = P(e.up), lo = P(e.lo);
  const open = ((lo[0] - up[0]) * nx + (lo[1] - up[1]) * ny) / w;
  const lid = (((up[0] + lo[0]) / 2 - cx) * nx + ((up[1] + lo[1]) / 2 - cy) * ny) / w;
  return {
    x: (dx * ux + dy * uy) / w,
    y: (dx * nx + dy * ny) / w,
    open, lid, w, cx, cy, ix: iris[0], iy: iris[1],
  };
}

function blend(bs, name) {
  if (!bs) return 0;
  for (const c of bs) if (c.categoryName === name) return c.score;
  return 0;
}

/**
 * Raw per-frame measurements from one FaceLandmarker result.
 * lm: 478 normalized landmarks, vw/vh: video size in px,
 * bs: blendshape categories (optional), mat: facial transformation matrix data (optional).
 */
export function measure(lm, vw, vh, bs, mat) {
  if (!lm || lm.length < 478) return null;
  // Assign iris groups to eyes by proximity (robust to index-order conventions).
  const ia = centroid(lm, IRIS_A, vw, vh), ib = centroid(lm, IRIS_B, vw, vh);
  const rc = centroid(lm, [EYES.right.l, EYES.right.r], vw, vh);
  const swap = Math.hypot(ia[0] - rc[0], ia[1] - rc[1]) > Math.hypot(ib[0] - rc[0], ib[1] - rc[1]);
  const R = eyeFrame(lm, EYES.right, swap ? ib : ia, vw, vh);
  const L = eyeFrame(lm, EYES.left, swap ? ia : ib, vw, vh);

  // Head cues from landmarks
  const a = [lm[33].x * vw, lm[33].y * vh], b = [lm[263].x * vw, lm[263].y * vh];
  const iod = Math.hypot(b[0] - a[0], b[1] - a[1]) || 1;
  const roll = Math.atan2(b[1] - a[1], b[0] - a[0]);
  const mx = (a[0] + b[0]) / 2, my = (a[1] + b[1]) / 2;
  const n = [lm[NOSE_TIP].x * vw - mx, lm[NOSE_TIP].y * vh - my];
  const c = Math.cos(-roll), s = Math.sin(-roll);
  const hx = (n[0] * c - n[1] * s) / iod, hy = (n[0] * s + n[1] * c) / iod;

  // Head rotation from transformation matrix (works for row- or column-major layout)
  let yaw = 0, pitch = 0;
  if (mat && mat.length >= 16) {
    yaw = (mat[8] - mat[2]) / 2;
    pitch = (mat[6] - mat[9]) / 2;
  }

  // Blendshape gaze cues
  const bsH = (blend(bs, 'eyeLookOutLeft') + blend(bs, 'eyeLookInRight')
             - blend(bs, 'eyeLookInLeft') - blend(bs, 'eyeLookOutRight')) / 2;
  const bsV = (blend(bs, 'eyeLookUpLeft') + blend(bs, 'eyeLookUpRight')
             - blend(bs, 'eyeLookDownLeft') - blend(bs, 'eyeLookDownRight')) / 2;
  const blink = Math.max(blend(bs, 'eyeBlinkLeft'), blend(bs, 'eyeBlinkRight'));

  return {
    L, R, roll, hx, hy, yaw, pitch, bsH, bsV, blink,
    fx: mx / vw - 0.5, fy: my / vh - 0.5, scale: iod / vw,
    open: (L.open + R.open) / 2,
  };
}

export const FEATURE_NAMES = [
  'eyeX', 'eyeY', 'Lx', 'Ly', 'Rx', 'Ry', 'open', 'lid', 'bsH', 'bsV',
  'yaw', 'pitch', 'roll', 'noseX', 'noseY', 'faceX', 'faceY', 'scale',
  'eyeX2', 'eyeY2', 'eyeXY',
];

export function featureVector(m) {
  const ex = (m.L.x + m.R.x) / 2, ey = (m.L.y + m.R.y) / 2;
  return [
    ex, ey, m.L.x, m.L.y, m.R.x, m.R.y, m.open, (m.L.lid + m.R.lid) / 2, m.bsH, m.bsV,
    m.yaw, m.pitch, m.roll, m.hx, m.hy, m.fx, m.fy, m.scale,
    ex * ex, ey * ey, ex * ey,
  ];
}

export function averageVectors(vs) {
  const d = vs[0].length, out = new Array(d).fill(0);
  for (const v of vs) for (let j = 0; j < d; j++) out[j] += v[j];
  for (let j = 0; j < d; j++) out[j] /= vs.length;
  return out;
}

// ---------- Ridge regression ----------

function solve(A, B) { // A: d×d, B: d×k (arrays of arrays). Gaussian elimination w/ pivoting.
  const d = A.length, k = B[0].length;
  const M = A.map((row, i) => [...row, ...B[i]]);
  for (let c = 0; c < d; c++) {
    let p = c;
    for (let r = c + 1; r < d; r++) if (Math.abs(M[r][c]) > Math.abs(M[p][c])) p = r;
    [M[c], M[p]] = [M[p], M[c]];
    const piv = M[c][c] || 1e-12;
    for (let j = c; j < d + k; j++) M[c][j] /= piv;
    for (let r = 0; r < d; r++) {
      if (r === c) continue;
      const f = M[r][c];
      if (f === 0) continue;
      for (let j = c; j < d + k; j++) M[r][j] -= f * M[c][j];
    }
  }
  return M.map((row) => row.slice(d));
}

function ridgeFit(Z, Y, Wt, lam) {
  // Z: standardized rows, Y: targets [x,y], Wt: sample weights
  const n = Z.length, d = Z[0].length;
  let sw = 0; const zm = new Array(d).fill(0), ym = [0, 0];
  for (let i = 0; i < n; i++) {
    const w = Wt[i]; sw += w;
    for (let j = 0; j < d; j++) zm[j] += w * Z[i][j];
    ym[0] += w * Y[i][0]; ym[1] += w * Y[i][1];
  }
  for (let j = 0; j < d; j++) zm[j] /= sw;
  ym[0] /= sw; ym[1] /= sw;
  const A = Array.from({ length: d }, () => new Array(d).fill(0));
  const B = Array.from({ length: d }, () => [0, 0]);
  const xc = new Array(d);
  for (let i = 0; i < n; i++) {
    const w = Wt[i];
    for (let j = 0; j < d; j++) xc[j] = Z[i][j] - zm[j];
    const y0 = Y[i][0] - ym[0], y1 = Y[i][1] - ym[1];
    for (let j = 0; j < d; j++) {
      const wx = w * xc[j];
      B[j][0] += wx * y0; B[j][1] += wx * y1;
      for (let k = j; k < d; k++) A[j][k] += wx * xc[k];
    }
  }
  for (let j = 0; j < d; j++) { for (let k = 0; k < j; k++) A[j][k] = A[k][j]; A[j][j] += lam * sw; }
  const Wm = solve(A, B);
  const b = [ym[0], ym[1]];
  for (let j = 0; j < d; j++) { b[0] -= zm[j] * Wm[j][0]; b[1] -= zm[j] * Wm[j][1]; }
  return { W: Wm, b };
}

function stats(X) {
  const n = X.length, d = X[0].length;
  const mean = new Array(d).fill(0), std = new Array(d).fill(0);
  for (const r of X) for (let j = 0; j < d; j++) mean[j] += r[j];
  for (let j = 0; j < d; j++) mean[j] /= n;
  for (const r of X) for (let j = 0; j < d; j++) std[j] += (r[j] - mean[j]) ** 2;
  for (let j = 0; j < d; j++) std[j] = Math.sqrt(std[j] / n) || 1;
  return { mean, std };
}

const standardize = (x, st) => x.map((v, j) => (v - st.mean[j]) / st.std[j]);

export function predict(model, f) {
  const z = standardize(f, model.st);
  let x = model.b[0], y = model.b[1];
  for (let j = 0; j < z.length; j++) { x += z[j] * model.W[j][0]; y += z[j] * model.W[j][1]; }
  return [x, y]; // normalized screen coords (0..1)
}

/**
 * samples: [{f: number[], y: [nx, ny], g: groupId, w?: weight}]
 * aspect: [W, H] in px, used to report errors in px.
 * Picks lambda by leave-one-point-out CV, drops outlier frames, refits.
 */
export function fitModel(samples, aspect, lambdas = [1e-4, 3e-4, 1e-3, 3e-3, 0.01, 0.03, 0.1, 0.3, 1]) {
  if (samples.length < 10) throw new Error('Not enough calibration samples');
  const [PW, PH] = aspect;
  const st = stats(samples.map((s) => s.f));
  const Z = samples.map((s) => standardize(s.f, st));
  const Y = samples.map((s) => s.y);
  const Wt = samples.map((s) => s.w ?? 1);
  const groups = [...new Set(samples.map((s) => s.g))];

  const cvErr = (lam) => {
    let tot = 0, cnt = 0;
    for (const g of groups) {
      const tr = [], te = [];
      samples.forEach((s, i) => (s.g === g ? te : tr).push(i));
      if (!te.length || tr.length < 5) continue;
      const m = ridgeFit(tr.map((i) => Z[i]), tr.map((i) => Y[i]), tr.map((i) => Wt[i]), lam);
      let px = 0, py = 0;
      for (const i of te) {
        let x = m.b[0], y = m.b[1];
        for (let j = 0; j < Z[i].length; j++) { x += Z[i][j] * m.W[j][0]; y += Z[i][j] * m.W[j][1]; }
        px += x; py += y;
      }
      px /= te.length; py /= te.length;
      const t = Y[te[0]];
      tot += Math.hypot((px - t[0]) * PW, (py - t[1]) * PH); cnt++;
    }
    return cnt ? tot / cnt : Infinity;
  };

  let best = lambdas[0], bestErr = Infinity;
  for (const lam of lambdas) {
    const e = cvErr(lam);
    if (e < bestErr) { bestErr = e; best = lam; }
  }

  // Fit, reject outlier frames (blinks, saccades), refit.
  let m = ridgeFit(Z, Y, Wt, best);
  const res = Z.map((z, i) => {
    let x = m.b[0], y = m.b[1];
    for (let j = 0; j < z.length; j++) { x += z[j] * m.W[j][0]; y += z[j] * m.W[j][1]; }
    return Math.hypot((x - Y[i][0]) * PW, (y - Y[i][1]) * PH);
  });
  const sorted = [...res].sort((a, b) => a - b);
  const med = sorted[Math.floor(sorted.length / 2)];
  const mad = [...res.map((r) => Math.abs(r - med))].sort((a, b) => a - b)[Math.floor(res.length / 2)];
  const thr = med + 3 * 1.4826 * mad + 1;
  const keep = res.map((r, i) => (r <= thr ? i : -1)).filter((i) => i >= 0);
  let dropped = 0;
  if (keep.length >= 10 && keep.length < Z.length) {
    dropped = Z.length - keep.length;
    m = ridgeFit(keep.map((i) => Z[i]), keep.map((i) => Y[i]), keep.map((i) => Wt[i]), best);
  }
  return { W: m.W, b: m.b, st, lambda: best, cvErrPx: bestErr, n: samples.length, dropped };
}

/** Refit with a fixed lambda and existing standardization (used for click-learning). */
export function refit(model, samples) {
  const Z = samples.map((s) => standardize(s.f, model.st));
  const m = ridgeFit(Z, samples.map((s) => s.y), samples.map((s) => s.w ?? 1), model.lambda);
  return { ...model, W: m.W, b: m.b, n: samples.length };
}

// ---------- One Euro filter (Casiez et al. 2012) ----------
export class OneEuro {
  constructor(minCutoff = 1, beta = 0.01, dCutoff = 1) {
    this.minCutoff = minCutoff; this.beta = beta; this.dCutoff = dCutoff;
    this.x = null; this.dx = 0; this.t = null;
  }
  static alpha(cut, dt) { const tau = 1 / (2 * Math.PI * cut); return 1 / (1 + tau / dt); }
  reset() { this.x = null; this.t = null; this.dx = 0; }
  filter(v, tMs) {
    if (this.x === null) { this.x = v; this.t = tMs; return v; }
    const dt = Math.max(1e-3, (tMs - this.t) / 1000); this.t = tMs;
    const d = (v - this.x) / dt;
    this.dx += OneEuro.alpha(this.dCutoff, dt) * (d - this.dx);
    const cut = this.minCutoff + this.beta * Math.abs(this.dx);
    this.x += OneEuro.alpha(cut, dt) * (v - this.x);
    return this.x;
  }
}

// ---------- Point layouts (normalized) ----------
const M = 0.06;
export const CALIB_POINTS = [
  [M, M], [0.5, M], [1 - M, M],
  [M, 0.5], [0.5, 0.5], [1 - M, 0.5],
  [M, 1 - M], [0.5, 1 - M], [1 - M, 1 - M],
  [0.28, 0.28], [0.72, 0.28], [0.28, 0.72], [0.72, 0.72],
];
export const VALID_POINTS = [[0.2, 0.2], [0.8, 0.2], [0.5, 0.5], [0.2, 0.8], [0.8, 0.8]];

export function shuffled(arr, seed = Date.now()) {
  const a = arr.slice();
  let s = seed % 2147483647 || 1;
  const rnd = () => ((s = (s * 16807) % 2147483647) - 1) / 2147483646;
  for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(rnd() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; }
  return a;
}
