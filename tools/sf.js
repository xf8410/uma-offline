#!/usr/bin/env node
/**
 * Unity SerializedFile v22 完整解析器（自研，零依赖）
 *
 * 对象表格式（字节级验证）：
 *   treeEnd: u32 LE objectCount
 *   每条 24 字节，4 字节对齐：
 *     +0  int64 LE  pathID     8 字节哈希，可能为负
 *     +8  int64 LE  byteStart  相对 dataOffset
 *     +16 u32   LE  byteSize
 *     +20 u32   LE  typeID
 *
 *   dataOffset = fileSize - max(byteStart_i + byteSize_i)   自校准
 *   dataOffset = header@36                                   备用
 *   绝对偏移 = dataOffset + byteStart
 *
 * 用法:
 *   node sf.js <CAB文件>              完整解析
 *   node sf.js <bundle目录> --batch   批量验证
 */
const fs = require("fs");
const path = require("path");

const NAMES = {1:"GameObject",4:"Transform",21:"Material",28:"Texture2D",43:"Mesh",
  48:"Shader",49:"TextAsset",74:"AnimationClip",83:"AudioClip",90:"Avatar",95:"Animator",
  114:"MonoBehaviour",115:"MonoScript",128:"Font",137:"SkinnedMeshRenderer",
  142:"AssetBundle",213:"Sprite",223:"Canvas",224:"RectTransform"};

const align4 = (p) => (p + 3) & ~3;

function readHeaderOffsets(b) {
  return {
    version:     b.readUInt32BE(8),
    metadataEnd: b.readUInt32BE(20),   // 对象表结束 + 1
    fileSizeHdr: b.readUInt32BE(28),
    dataOffset:  b.readUInt32BE(36),   // 对象数据区起点
  };
}

function parseTypes(b) {
  let p = 48; while (p < b.length && b[p] !== 0) p++; p++;
  const platform = b.readUInt32LE(p); p += 4;
  const typeTreeEnabled = b[p++] !== 0;
  const typeCount = b.readUInt32LE(p); p += 4;
  const types = [];
  for (let t = 0; t < typeCount; t++) {
    const classId = b.readUInt32LE(p); p += 4;
    p += 1;
    const si = b.readInt16LE(p); p += 2;
    p += (si >= 0) ? 32 : 16;
    const nc = b.readUInt32LE(p); p += 4;
    const ss = b.readUInt32LE(p); p += 4;
    const nodes = [];
    for (let n = 0; n < nc; n++, p += 32) {
      if (p + 32 > b.length) return null;
      nodes.push({ name: b.readUInt32LE(p+8), type: b.readUInt32LE(p+4), size: b.readInt32LE(p+12), idx: b.readUInt32LE(p+16) });
    }
    const strBuf = b.subarray(p, p + ss); p += ss + 4;
    const getStr = (off) => {
      const v = off >>> 0;
      if (v & 0x80000000) return `<common:${v & 0x7FFFFFFF}>`;
      if (v >= strBuf.length) return "?";
      let e = v; while (e < strBuf.length && strBuf[e] !== 0) e++;
      return strBuf.subarray(v, e).toString();
    };
    types.push({ classId, scriptIdx: si, nodes, getStr });
  }
  return { platform, typeTreeEnabled, typeCount, types, treeEnd: p };
}

function readTable(b, start, typeCount, sfSize, le) {
  if (start < 0 || start + 4 > sfSize) return null;
  const count = le ? b.readUInt32LE(start) : b.readUInt32BE(start);
  if (count <= 0 || count > 200000) return null;
  const recs = [];
  let p = start + 4;
  for (let i = 0; i < count; i++) {
    p = align4(p);
    if (p + 24 > sfSize) return null;
    const pathID = Number(le ? b.readBigInt64LE(p) : b.readBigInt64BE(p));
    const byteStart = Number(le ? b.readBigInt64LE(p + 8) : b.readBigInt64BE(p + 8));
    const byteSize = le ? b.readUInt32LE(p + 16) : b.readUInt32BE(p + 16);
    const typeID = le ? b.readUInt32LE(p + 20) : b.readUInt32BE(p + 20);
    if (byteStart < 0 || byteSize < 0 || byteSize > sfSize) return null;
    if (typeCount > 0 && typeID >= typeCount) return null;
    recs.push({ pathID, byteStart, byteSize, typeID });
    p += 24;
  }
  return { count, recs, tableEnd: align4(p) };
}

function locateDataOffset(recs, tableEnd, sfSize, headerDataOffset) {
  let maxEnd = 0;
  for (const r of recs) maxEnd = Math.max(maxEnd, r.byteStart + r.byteSize);
  const tries = [];
  if (maxEnd > 0 && maxEnd <= sfSize) tries.push({ base: sfSize - maxEnd, src: "calibrated" });
  if (Number.isInteger(headerDataOffset) && headerDataOffset > 0)
    tries.push({ base: headerDataOffset, src: "header@36" });
  for (const t of tries) {
    if (t.base < tableEnd || t.base > sfSize) continue;
    let ok = true;
    for (const r of recs) {
      const s = t.base + r.byteStart;
      if (s < t.base || s + r.byteSize > sfSize) { ok = false; break; }
    }
    if (ok) return t;
  }
  return null;
}

function parseObjectTable(b, treeEnd, typeCount, headerDataOffset) {
  const sfSize = b.length;
  const starts = [treeEnd];
  for (let d = 4; d <= 256; d += 4) starts.push(treeEnd + d);
  for (let d = 4; d <= 32; d += 4) starts.push(treeEnd - d);
  for (const s of starts) {
    for (const le of [true, false]) {
      const t = readTable(b, s, typeCount, sfSize, le);
      if (!t) continue;
      const loc = locateDataOffset(t.recs, t.tableEnd, sfSize, headerDataOffset);
      if (!loc) continue;
      for (const r of t.recs) r.off = loc.base + r.byteStart;
      return { ...t, dataOffset: loc.base, baseSrc: loc.src, endian: le ? "LE" : "BE", tableStart: s };
    }
  }
  return null;
}

function readName(b, off) {
  if (off < 0 || off + 4 > b.length) return null;
  const n = b.readUInt32LE(off);
  if (n <= 0 || n > 4096 || off + 4 + n > b.length) return null;
  const s = b.toString("utf8", off + 4, off + 4 + n);
  return /^[\x20-\x7e]+$/.test(s) ? s : null;
}

/** 从 bundle 里取出 SerializedFile 缓冲（含 LZ4 解压） */
function loadSF(file) {
  const { lz4BlockDecode } = require("./lz4block.js");
  const align = (n, a) => Math.ceil(n / a) * a;
  const b = fs.readFileSync(file);
  let p = 0;
  const cstr = () => { const s = p; while (p < b.length && b[p] !== 0) p++; p++; return b.subarray(s, p - 1).toString(); };
  if (cstr() !== "UnityFS") {
    // 可能直接就是 CAB
    return { sf: b, nodes: [] };
  }
  b.readUInt32BE(p); p += 4;
  cstr(); cstr(); p += 8;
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
  const data = Buffer.concat(chunks);
  const sfNode = nodes.find(n => !n.path.endsWith(".resS"));
  if (!sfNode) return { sf: data, nodes };
  return { sf: data.subarray(sfNode.offset, sfNode.offset + sfNode.size), nodes };
}

function analyze(file) {
  const { sf, nodes } = loadSF(file);
  const hdr = readHeaderOffsets(sf);
  const t = parseTypes(sf);
  if (!t) return { err: "类型树失败" };
  const tbl = parseObjectTable(sf, t.treeEnd, t.typeCount, hdr.dataOffset);
  return { sf, nodes, hdr, types: t, tbl };
}

// ---------- CLI ----------
const target = process.argv[2];
const mode = process.argv[3] || "";

if (!target) { console.log("用法: node sf.js <bundle|dir> [--batch]"); process.exit(1); }

if (mode === "--batch") {
  const files = fs.readdirSync(target).filter(f => fs.statSync(path.join(target, f)).isFile());
  let ok = 0, fail = 0, noTable = 0;
  const fails = [];
  for (const f of files) {
    try {
      const r = analyze(path.join(target, f));
      if (r.err || !r.tbl) { noTable++; fails.push(f + ": " + (r.err || "无对象表")); continue; }
      let bad = 0;
      for (const o of r.tbl.recs) {
        if (o.off + o.byteSize > r.sf.length) bad++;
        if (o.byteSize === 0) bad++;
      }
      if (bad) { fails.push(f + ": " + bad + " 个对象越界"); fail++; }
      else ok++;
    } catch (e) { fail++; fails.push(f + ": " + e.message.slice(0, 40)); }
  }
  console.log(`扫描 ${files.length}: 成功 ${ok}  无对象表 ${noTable}  失败 ${fail}`);
  if (fails.length) { console.log("\n前 5 个失败:"); fails.slice(0, 5).forEach(x => console.log("  " + x)); }
  process.exit(0);
}

const r = analyze(target);
if (r.err) { console.log(r.err); process.exit(1); }
const { sf, nodes, hdr, types, tbl } = r;
console.log(`SerializedFile v${hdr.version}  platform=${types.platform}  typeTree=${types.typeTreeEnabled}`);
console.log(`类型 ${types.typeCount} 个   文件 ${sf.length} 字节   treeEnd ${types.treeEnd}`);
console.log(`header: metaEnd=${hdr.metadataEnd} fileSize=${hdr.fileSizeHdr} dataOffset=${hdr.dataOffset}`);
console.log("");
types.types.forEach((t, i) => {
  console.log(`[${i}] classId=${String(t.classId).padStart(3)} ${(NAMES[t.classId]||"?").padEnd(16)} nodes=${String(t.nodes.length).padStart(3)}`);
});
console.log("");
if (!tbl) { console.log("对象表解析失败"); process.exit(1); }
console.log(`对象表: count=${tbl.count}  起点=${tbl.tableStart}  endian=${tbl.endian}  dataOffset=${tbl.dataOffset} (${tbl.baseSrc})`);
console.log("");
for (let i = 0; i < Math.min(tbl.recs.length, 20); i++) {
  const o = tbl.recs[i];
  const t = types.types[o.typeID];
  const nm = t ? (NAMES[t.classId] || "class" + t.classId) : "?";
  const name = readName(sf, o.off) || "";
  const oob = o.off + o.byteSize > sf.length ? " ✗越界" : "";
  console.log(`  obj${String(i).padStart(2)}: type=${String(o.typeID).padStart(2)} ${nm.padEnd(16)} off=${String(o.off).padStart(6)} size=${String(o.byteSize).padStart(6)}  ${name}${oob}`);
}
if (tbl.recs.length > 20) console.log(`  ... 共 ${tbl.recs.length} 个对象`);
