#!/usr/bin/env node
/**
 * Material 参数扫描（不依赖对象表）
 * 从 bundle 数据区直接提取材质参数名和可能的颜色值
 *
 * 用法: node matscan.js <bundle> 
 *       node matscan.js <目录> --batch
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
  p += 8;
  const cib = b.readUInt32BE(p); p += 4;
  const uib = b.readUInt32BE(p); p += 4;
  const flags = b.readUInt32BE(p); p += 4;
  const pad = (flags & 0x200) !== 0;
  const is = pad ? align(p, 16) : p;
  const info = lz4BlockDecode(b, is, is + cib, uib);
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
  let dp = is + cib; if (pad) dp = align(dp, 16);
  const chunks = [];
  for (const blk of blocks) {
    const rb = b.subarray(dp, dp + blk.c); dp += blk.c;
    try { chunks.push((blk.f & 0x3F) === 0 ? rb : lz4BlockDecode(rb, 0, rb.length, blk.u)); }
    catch (e) { break; }
  }
  return { nodes, data: B.concat(chunks) };
}

/** 扫所有字符串 */
function scanStrings(buf, minLen = 4, maxLen = 100) {
  const out = [];
  const seen = new Set();
  for (let i = 0; i < buf.length - 8; i++) {
    const len = buf.readUInt32LE(i);
    if (len < minLen || len > maxLen) continue;
    if (i + 4 + len > buf.length) continue;
    let ok = true;
    for (let k = 0; k < len; k++) { const c = buf[i + 4 + k]; if (c < 0x20 || c > 0x7e) { ok = false; break; } }
    if (!ok) continue;
    const s = buf.subarray(i + 4, i + 4 + len).toString();
    const key = i + ":" + s;
    if (!seen.has(key)) { seen.add(key); out.push({ offset: i, s }); }
  }
  return out;
}

/** 在字符串后面找 float4 颜色值 */
function findFloatsAfter(buf, offset, count) {
  const start = offset;
  const vals = [];
  for (let i = 0; i < count; i++) {
    const p = start + i * 4;
    if (p + 4 > buf.length) break;
    const f = buf.readFloatLE(p);
    vals.push(Number.isFinite(f) ? Math.round(f * 10000) / 10000 : null);
  }
  return vals;
}

const target = process.argv[2];
const isBatch = process.argv[3] === "--batch";

function analyze(file) {
  const u = readBundle(file);
  if (!u || !u.data.length) return null;
  const sfNode = u.nodes.find(n => !n.path.endsWith(".resS"));
  if (!sfNode) return null;
  const sf = u.data.subarray(sfNode.offset, sfNode.offset + sfNode.size);
  const strs = scanStrings(sf);
  const props = strs.filter(x => /^_[A-Z][A-Za-z0-9_]*$/.test(x.s));
  const texPaths = strs.filter(x => /\.(png|jpg|dds|tex)$/i.test(x.s) || /^assets\/.*\.a$/.test(x.s));
  const matNames = strs.filter(x => /\.(mat)$/i.test(x.s) || /^UI\//.test(x.s));
  return { props, texPaths, matNames, total: strs.length, sfSize: sf.length };
}

if (isBatch) {
  const files = fs.readdirSync(target).filter(f => fs.statSync(path.join(target, f)).isFile());
  const allProps = new Map();
  let ok = 0, fail = 0, withMat = 0;
  for (const f of files) {
    try {
      const r = analyze(path.join(target, f));
      if (!r) { fail++; continue; }
      ok++;
      if (r.matNames.length || r.props.length > 5) withMat++;
      for (const p of r.props) allProps.set(p.s, (allProps.get(p.s) || 0) + 1);
    } catch (e) { fail++; }
  }
  console.log(`扫描 ${files.length}：成功 ${ok} 失败 ${fail}  含材质参数 ${withMat}`);
  console.log(`唯一参数名: ${allProps.size}`);
  console.log("");
  const sorted = [...allProps.entries()].sort((a, b) => b[1] - a[1]);
  console.log("出现最多的 30 个参数：");
  sorted.slice(0, 30).forEach(([k, v]) => console.log(`  ${String(v).padStart(5)}  ${k}`));
  fs.writeFileSync("/sdcard/umameta/out/matprops.txt", sorted.map(([k,v])=>`${v}\t${k}`).join("\n"));
} else {
  const r = analyze(target);
  if (!r) { console.log("解析失败"); process.exit(1); }
  console.log(`SF 大小: ${r.sfSize}  字符串: ${r.total}`);
  console.log(`\n=== 材质参数 (${r.props.length}) ===`);
  r.props.forEach(p => console.log(`  @${p.offset}  ${p.s}`));
  console.log(`\n=== 纹理路径 (${r.texPaths.length}) ===`);
  r.texPaths.slice(0, 15).forEach(p => console.log(`  ${p.s}`));
  console.log(`\n=== 材质名 (${r.matNames.length}) ===`);
  r.matNames.slice(0, 15).forEach(p => console.log(`  ${p.s}`));
}
