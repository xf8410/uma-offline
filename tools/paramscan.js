#!/usr/bin/env node
/**
 * 材质参数穷举工具
 * 从所有 bundle 里扫出 Shader 属性名 / Material 属性名
 * 按类别聚类：描边 / 头发高光 / 皮肤 / 眼睛 / 其他
 *
 * 用法: node paramscan.js <bundle目录> <输出文件>
 */
const fs = require("fs");
const path = require("path");
const B = require("buffer").Buffer;
const { lz4BlockDecode } = require("./lz4block.js");
const align = (n, a) => Math.ceil(n / a) * a;

function readBundle(file) {
  const b = fs.readFileSync(file);
  let p = 0;
  const cstr = () => { const s = p; while (p < b.length && b[p] !== 0) p++; p++; return b.subarray(s, p - 1).toString(); };
  if (cstr() !== "UnityFS") return null;
  b.readUInt32BE(p); p += 4;
  cstr(); cstr();
  const size = Number(b.readBigInt64BE(p)); p += 8;
  const cib = b.readUInt32BE(p); p += 4;
  const uib = b.readUInt32BE(p); p += 4;
  const flags = b.readUInt32BE(p); p += 4;
  const compType = flags & 0x3F, atEnd = (flags & 0x80) !== 0, pad = (flags & 0x200) !== 0;
  let infoStart = atEnd ? b.length - cib : (pad ? align(p, 16) : p);
  const raw = b.subarray(infoStart, infoStart + cib);
  let info;
  try { info = compType === 0 ? raw : lz4BlockDecode(raw, 0, raw.length, uib); }
  catch (e) { return null; }
  let q = (info.readUInt32BE(0) === 0 && info.readUInt32BE(16) !== 0) ? 16 : 0;
  const bc = info.readUInt32BE(q); q += 4;
  const blocks = [];
  for (let i = 0; i < bc; i++) { blocks.push({ u: info.readUInt32BE(q), c: info.readUInt32BE(q+4), f: info.readUInt16BE(q+8) }); q += 10; }
  const nc = info.readUInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nc; i++) {
    const off = Number(info.readBigInt64BE(q)); q += 8;
    const ns = Number(info.readBigInt64BE(q)); q += 8;
    q += 4;
    const s = q; while (q < info.length && info[q] !== 0) q++;
    nodes.push({ path: info.subarray(s, q).toString(), offset: off, size: ns }); q++;
  }
  let dp = infoStart + cib; if (pad) dp = align(dp, 16);
  const chunks = [];
  for (const blk of blocks) {
    const rb = b.subarray(dp, dp + blk.c); dp += blk.c;
    try { chunks.push((blk.f & 0x3F) === 0 ? rb : lz4BlockDecode(rb, 0, rb.length, blk.u)); } catch (e) { break; }
  }
  return { nodes, data: B.concat(chunks) };
}

/** 从数据里扫所有「_XxxYyy」形式的属性名 */
function scanProps(buf) {
  const out = new Set();
  for (let i = 0; i < buf.length - 8; i++) {
    const len = buf.readUInt32LE(i);
    if (len < 3 || len > 80) continue;
    if (i + 4 + len > buf.length) continue;
    const s = buf.subarray(i + 4, i + 4 + len);
    let ok = true;
    for (let k = 0; k < len; k++) { const c = s[k]; if (c < 0x20 || c > 0x7e) { ok = false; break; } }
    if (!ok) continue;
    const str = s.toString();
    if (/^_[A-Z][A-Za-z0-9_]*$/.test(str)) out.add(str);
  }
  return [...out];
}

/** 分类规则 */
const CATEGORIES = {
  "描边 Outline": /^_(Outline|Line|Edge|Rim)/i,
  "头发 Hair": /^_(Hair|Aniso|Kajiya|MatCap|SpecShade|Highlight)/i,
  "皮肤 Skin": /^_(Skin|SSS|Subsurface|Translucen)/i,
  "眼睛 Eye": /^_(Eye|Iris|Pupil|EyeSpec)/i,
  "光照 Lighting": /^_(Light|Shadow|Ambient|Toon|Shade)/i,
  "颜色 Color": /^_(Color|Tint|BaseColor|MainColor)/i,
  "贴图 Texture": /^_(MainTex|BaseMap|NormalMap|MaskMap|Tex|Map)/i,
  "透明 Alpha": /^_(Alpha|Cutoff|Dither|Clip)/i,
  "其他": /^_/,
};

const dir = process.argv[2], outFile = process.argv[3];
const files = fs.readdirSync(dir).filter(f => fs.statSync(path.join(dir, f)).isFile());
const all = new Set();
let ok = 0, fail = 0;
for (const f of files) {
  try {
    const r = readBundle(path.join(dir, f));
    if (!r || !r.data.length) { fail++; continue; }
    const sf = r.nodes.find(n => !n.path.endsWith(".resS"));
    if (!sf) { fail++; continue; }
    const data = r.data.subarray(sf.offset, sf.offset + sf.size);
    scanProps(data).forEach(p => all.add(p));
    ok++;
  } catch (e) { fail++; }
}

const grouped = {};
for (const p of [...all].sort()) {
  let cat = "其他";
  for (const [k, re] of Object.entries(CATEGORIES)) { if (re.test(p)) { cat = k; break; } }
  (grouped[cat] ||= []).push(p);
}

const lines = [];
lines.push(`# 材质参数穷举结果`);
lines.push(`# 扫描 ${files.length} 个 bundle：成功 ${ok} 失败 ${fail}`);
lines.push(`# 唯一属性名 ${all.size} 个`);
lines.push("");
for (const [cat, arr] of Object.entries(grouped).sort((a,b)=>b[1].length-a[1].length)) {
  lines.push(`## ${cat} (${arr.length})`);
  arr.forEach(x => lines.push(`  ${x}`));
  lines.push("");
}
fs.writeFileSync(outFile, lines.join("\n"));
console.log(`扫描 ${files.length}：成功 ${ok} 失败 ${fail}`);
console.log(`唯一属性名: ${all.size}`);
console.log("");
for (const [cat, arr] of Object.entries(grouped).sort((a,b)=>b[1].length-a[1].length)) {
  console.log(`  ${cat.padEnd(16)} ${arr.length}`);
}
console.log(`\n输出: ${outFile}`);
