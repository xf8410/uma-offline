#!/usr/bin/env node
/**
 * 渲染差异对比工具
 * 用法:
 *   node renderediff.js ref.png ours.png [--heatmap out.png] [--region x,y,w,h]
 *
 * 输出指标:
 *   AE     平均绝对误差（0~255）
 *   RMSE   均方根误差
 *   PSNR   峰值信噪比（dB，越高越好）
 *   SSIM   结构相似度（0~1，越高越好）
 *   ΔHue   色相平均偏移（度）
 *   ΔSat   饱和度平均偏移（0~1）
 *   差异率  差异 > 阈值 的像素占比
 */
const fs = require("fs");
const { decodePNG, encodePNG } = require("./pngdec.js");

function rgb2hsv(r, g, b) {
  r /= 255; g /= 255; b /= 255;
  const mx = Math.max(r, g, b), mn = Math.min(r, g, b), d = mx - mn;
  let h = 0;
  if (d !== 0) {
    if (mx === r) h = ((g - b) / d) % 6;
    else if (mx === g) h = (b - r) / d + 2;
    else h = (r - g) / d + 4;
    h *= 60; if (h < 0) h += 360;
  }
  const s = mx === 0 ? 0 : d / mx;
  return [h, s, mx];
}

function ssim(a, b, w, h, stride) {
  // 8x8 分块 SSIM
  const C1 = (0.01 * 255) ** 2, C2 = (0.03 * 255) ** 2;
  let total = 0, blocks = 0;
  const B = 8;
  for (let by = 0; by + B <= h; by += B) {
    for (let bx = 0; bx + B <= w; bx += B) {
      let sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
      const n = B * B;
      for (let y = 0; y < B; y++) {
        for (let x = 0; x < B; x++) {
          const i = ((by + y) * w + (bx + x)) * stride;
          // 用亮度
          const va = 0.299 * a[i] + 0.587 * a[i+1] + 0.114 * a[i+2];
          const vb = 0.299 * b[i] + 0.587 * b[i+1] + 0.114 * b[i+2];
          sa += va; sb += vb; saa += va * va; sbb += vb * vb; sab += va * vb;
        }
      }
      const ma = sa / n, mb = sb / n;
      const va = saa / n - ma * ma, vb = sbb / n - mb * mb;
      const cov = sab / n - ma * mb;
      const s = ((2 * ma * mb + C1) * (2 * cov + C2)) / ((ma * ma + mb * mb + C1) * (va + vb + C2));
      total += s; blocks++;
    }
  }
  return blocks ? total / blocks : 1;
}

function compare(ref, ours, region) {
  if (ref.width !== ours.width || ref.height !== ours.height) {
    throw new Error(`尺寸不一致: ${ref.width}x${ref.height} vs ${ours.width}x${ours.height}`);
  }
  const w = ref.width, h = ref.height;
  let x0 = 0, y0 = 0, x1 = w, y1 = h;
  if (region) { [x0, y0, x1, y1] = [region[0], region[1], region[0] + region[2], region[1] + region[3]]; }
  x1 = Math.min(x1, w); y1 = Math.min(y1, h);

  let sumAE = 0, sumSq = 0, n = 0;
  let sumDH = 0, sumDS = 0, diffPix = 0;
  const DIFF_THRESH = 0.05 * 255;
  for (let y = y0; y < y1; y++) {
    for (let x = x0; x < x1; x++) {
      const i = (y * w + x) * 4;
      const dr = Math.abs(ref.rgba[i] - ours.rgba[i]);
      const dg = Math.abs(ref.rgba[i+1] - ours.rgba[i+1]);
      const db = Math.abs(ref.rgba[i+2] - ours.rgba[i+2]);
      const ae = (dr + dg + db) / 3;
      sumAE += ae; sumSq += dr*dr + dg*dg + db*db;
      if (ae > DIFF_THRESH) diffPix++;
      const [h1, s1] = rgb2hsv(ref.rgba[i], ref.rgba[i+1], ref.rgba[i+2]);
      const [h2, s2] = rgb2hsv(ours.rgba[i], ours.rgba[i+1], ours.rgba[i+2]);
      let dh = Math.abs(h1 - h2); if (dh > 180) dh = 360 - dh;
      sumDH += dh; sumDS += Math.abs(s1 - s2);
      n++;
    }
  }
  const mse = sumSq / (n * 3);
  return {
    pixels: n,
    width: x1 - x0, height: y1 - y0,
    AE: sumAE / n,
    RMSE: Math.sqrt(mse),
    PSNR: mse === 0 ? 999 : 20 * Math.log10(255 / Math.sqrt(mse)),
    SSIM: ssim(ref.rgba, ours.rgba, w, h, 4),
    dHue: sumDH / n,
    dSat: sumDS / n,
    diffRate: diffPix / n
  };
}

function heatmap(ref, ours, outPath) {
  const w = ref.width, h = ref.height;
  const out = Buffer.alloc(w * h * 4);
  for (let i = 0; i < w * h; i++) {
    const o = i * 4;
    const dr = Math.abs(ref.rgba[o] - ours.rgba[o]);
    const dg = Math.abs(ref.rgba[o+1] - ours.rgba[o+1]);
    const db = Math.abs(ref.rgba[o+2] - ours.rgba[o+2]);
    const d = (dr + dg + db) / 3;
    // 灰度底 + 红色高亮
    const g = 0.299 * ref.rgba[o] + 0.587 * ref.rgba[o+1] + 0.114 * ref.rgba[o+2];
    const base = Math.floor(g * 0.35);
    const heat = Math.min(255, Math.floor(d * 4));
    out[o] = Math.min(255, base + heat);
    out[o+1] = base;
    out[o+2] = base;
    out[o+3] = 255;
  }
  fs.writeFileSync(outPath, encodePNG(w, h, out));
}

function grade(m) {
  if (m.SSIM >= 0.98 && m.diffRate < 0.02) return "优秀（几乎一致）";
  if (m.SSIM >= 0.95 && m.diffRate < 0.05) return "可接受";
  if (m.SSIM >= 0.85 && m.diffRate < 0.15) return "有明显差异";
  return "不合格";
}

const argv = process.argv.slice(2);
if (argv.length < 2) {
  console.log("用法: node renderediff.js ref.png ours.png [--heatmap out.png] [--region x,y,w,h]");
  process.exit(1);
}
const refP = decodePNG(fs.readFileSync(argv[0]));
const ourP = decodePNG(fs.readFileSync(argv[1]));
let hm = null, region = null;
for (let i = 2; i < argv.length; i++) {
  if (argv[i] === "--heatmap") hm = argv[++i];
  if (argv[i] === "--region") region = argv[++i].split(",").map(Number);
}
const m = compare(refP, ourP, region);
console.log(`对比: ${argv[0]}  vs  ${argv[1]}`);
console.log(`尺寸: ${m.width}x${m.height}  (${m.pixels} 像素)`);
console.log("");
console.log(`  平均绝对误差 AE  ${m.AE.toFixed(2)} / 255`);
console.log(`  均方根误差   RMSE ${m.RMSE.toFixed(2)}`);
console.log(`  峰值信噪比   PSNR ${m.PSNR.toFixed(2)} dB`);
console.log(`  结构相似度   SSIM ${m.SSIM.toFixed(4)}`);
console.log(`  色相偏移     ΔHue ${m.dHue.toFixed(2)}°`);
console.log(`  饱和偏移     ΔSat ${m.dSat.toFixed(4)}`);
console.log(`  差异率       ${(m.diffRate * 100).toFixed(2)}%`);
console.log("");
console.log(`  判定: ${grade(m)}`);
if (hm) { heatmap(refP, ourP, hm); console.log(`  热力图: ${hm}`); }
