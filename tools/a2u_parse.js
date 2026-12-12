#!/usr/bin/env node
/**
 * a2u_parse.js —— AnimateToUnity (A2U) 资源解析器
 * 纯 Node，零依赖，类型树驱动
 *
 * 用法:
 *   node a2u_parse.js <bundle>                  摘要
 *   node a2u_parse.js <bundle> --json out.json  全量 JSON
 *   node a2u_parse.js <bundle> --dump <pathID>  单对象字段
 *   node a2u_parse.js <bundle> --selftest       打印 hex 中间值
 */
const fs = require("fs");
const path = require("path");

const COMMON = (() => {
  for (const p of ["/sdcard/umameta/tools/uma-asset/common_strings.json", "/sdcard/umameta/tools/common_strings.json"]) {
    try { return JSON.parse(fs.readFileSync(p, "utf8")); } catch (e) {}
  }
  return {};
})();

/* ---------- LZ4 ---------- */
function lz4BlockDecode(src, s, e, dstSize) {
  const dst = Buffer.alloc(dstSize);
  let i = s, d = 0, iter = 0;
  while (i < e) {
    if (++iter > 1e8) throw new Error("lz4 iter");
    const tok = src[i++];
    let lit = tok >> 4;
    if (lit === 15) { let b; do { b = src[i++]; lit += b; } while (b === 255); }
    for (let k = 0; k < lit; k++) dst[d++] = src[i++];
    if (i >= e) break;
    const off = src[i] | (src[i + 1] << 8); i += 2;
    let ml = tok & 15;
    if (ml === 15) { let b; do { b = src[i++]; ml += b; } while (b === 255); }
    ml += 4;
    let ref = d - off;
    for (let k = 0; k < ml; k++) dst[d++] = dst[ref++];
  }
  return dst.subarray(0, d);
}
const align16 = n => (n + 15) & ~15;
const align4 = n => (n + 3) & ~3;

/* ---------- UnityFS ---------- */
function parseUnityFS(buf) {
  if (buf.toString("latin1", 0, 7) !== "UnityFS") throw new Error("不是 UnityFS");
  const format = buf.readUInt32BE(8);
  let p = 12;
  const cstr = () => { const s = p; while (p < buf.length && buf[p] !== 0) p++; const r = buf.toString("utf8", s, p); p++; return r; };
  const uv = cstr(), rev = cstr();
  const size = Number(buf.readBigInt64BE(p)); p += 8;
  const cib = buf.readUInt32BE(p); p += 4;
  const uib = buf.readUInt32BE(p); p += 4;
  const flags = buf.readUInt32BE(p); p += 4;
  const padStart = (flags & 0x200) !== 0;
  const compType = flags & 0x3f;
  const infoStart = padStart ? align16(p) : p;
  const infoRaw = buf.subarray(infoStart, infoStart + cib);
  let info;
  if (compType === 0) info = Buffer.from(infoRaw);
  else info = lz4BlockDecode(infoRaw, 0, infoRaw.length, uib);

  let q = (info.readUInt32BE(0) === 0 && info.length > 20 && info.readUInt32BE(16) !== 0) ? 16 : 0;
  const bc = info.readUInt32BE(q); q += 4;
  const blocks = [];
  for (let i = 0; i < bc; i++) { blocks.push({ u: info.readUInt32BE(q), c: info.readUInt32BE(q + 4), f: info.readUInt16BE(q + 8) }); q += 10; }
  const nc = info.readUInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nc; i++) {
    const off = Number(info.readBigInt64BE(q)); q += 8;
    const ns = Number(info.readBigInt64BE(q)); q += 8;
    q += 4;
    const s = q; while (q < info.length && info[q] !== 0) q++;
    nodes.push({ path: info.subarray(s, q).toString(), offset: off, size: ns }); q++;
  }
  let dp = infoStart + cib; if (padStart) dp = align16(dp);
  const chunks = [];
  for (const b of blocks) {
    const raw = buf.subarray(dp, dp + b.c); dp += b.c;
    chunks.push((b.f & 0x3f) === 0 ? raw : lz4BlockDecode(raw, 0, raw.length, b.u));
  }
  return { format, compType, flags, blocks, nodes, data: Buffer.concat(chunks), uv, rev };
}

/* ---------- SerializedFile ---------- */
function parseSF(buf) {
  const version = buf.readUInt32BE(8);
  const metadataEnd = Number(buf.readBigUInt64BE(16));
  const fileSize = Number(buf.readBigUInt64BE(24));
  const dataOffset = Number(buf.readBigUInt64BE(32));
  let p = 48; while (p < buf.length && buf[p] !== 0) p++;
  const unityVersion = buf.subarray(48, p).toString(); p++;
  const platform = buf.readInt32LE(p); p += 4;
  const typeTreeEnabled = buf[p++] !== 0;
  const typeCount = buf.readInt32LE(p); p += 4;

  const types = [];
  for (let t = 0; t < typeCount; t++) {
    const classId = buf.readInt32LE(p); p += 4;
    p += 1;
    const si = buf.readInt16LE(p); p += 2;
    let scriptID = null;
    if (classId === 114) { scriptID = buf.subarray(p, p + 16).toString("hex"); p += 16; }
    const hash = buf.subarray(p, p + 16).toString("hex"); p += 16;
    const nc = buf.readInt32LE(p); p += 4;
    const ss = buf.readInt32LE(p); p += 4;
    const flat = [];
    for (let n = 0; n < nc; n++, p += 32) {
      flat.push({
        level: buf.readUInt8(p + 2), flags: buf.readUInt8(p + 3),
        type: buf.readUInt32LE(p + 4), name: buf.readUInt32LE(p + 8),
        byteSize: buf.readInt32LE(p + 12), idx: buf.readUInt32LE(p + 16),
        meta: buf.readUInt32LE(p + 20)
      });
    }
    const strBuf = buf.subarray(p, p + ss); p += ss + 4;
    const getStr = (off) => {
      const v = off >>> 0;
      if (v & 0x80000000) { const i = v & 0x7FFFFFFF; return COMMON[i] || ("<c" + i + ">"); }
      if (v >= strBuf.length) return "?";
      let e = v; while (e < strBuf.length && strBuf[e] !== 0) e++;
      return strBuf.subarray(v, e).toString();
    };
    const root = { level: -1, children: [], name: "Base", type: "Base", meta: 0, byteSize: -1 };
    const stack = [root];
    for (const f of flat) {
      while (stack.length > 1 && stack[stack.length - 1].level >= f.level) stack.pop();
      const node = {
        level: f.level, type: getStr(f.type), name: getStr(f.name),
        byteSize: f.byteSize, meta: f.meta, children: []
      };
      stack[stack.length - 1].children.push(node);
      stack.push(node);
    }
    types.push({ classId, scriptID, hash, tree: root.children[0] || root, nodeCount: nc });
  }
  return { version, metadataEnd, fileSize, dataOffset, unityVersion, platform, typeTreeEnabled, typeCount, types, tableStart: p };
}

function parseObjects(buf, tableStart, typeCount) {
  const count = buf.readUInt32LE(tableStart);
  if (count <= 0 || count > 200000) return null;
  const recs = [];
  let p = tableStart + 4;
  for (let i = 0; i < count; i++) {
    p = align4(p);
    if (p + 24 > buf.length) return null;
    recs.push({
      pathID: Number(buf.readBigInt64LE(p)),
      byteStart: Number(buf.readBigInt64LE(p + 8)),
      byteSize: buf.readUInt32LE(p + 16),
      typeID: buf.readUInt32LE(p + 20)
    });
    p += 24;
  }
  const tableEnd = align4(p);
  const headerDataOffset = buf.readUInt32BE(36);
  let maxEnd = 0;
  for (const r of recs) maxEnd = Math.max(maxEnd, r.byteStart + r.byteSize);
  const tries = [];
  if (maxEnd > 0 && maxEnd <= buf.length) tries.push(buf.length - maxEnd);
  if (headerDataOffset > 0) tries.push(headerDataOffset);
  for (const base of tries) {
    if (base < tableEnd || base > buf.length) continue;
    let ok = true;
    for (const r of recs) if (base + r.byteStart + r.byteSize > buf.length) { ok = false; break; }
    if (!ok) continue;
    for (const r of recs) r.off = base + r.byteStart;
    return { count, recs, dataOffset: base, tableEnd };
  }
  return null;
}

/* ---------- 类型树驱动读取 ---------- */
class Reader {
  constructor(b, p) { this.b = b; this.p = p; }
  a(n) { n = n || 4; this.p = (this.p + n - 1) & ~(n - 1); }
  u8() { const v = this.b.readUInt8(this.p); this.p += 1; return v; }
  i8() { const v = this.b.readInt8(this.p); this.p += 1; return v; }
  i16() { const v = this.b.readInt16LE(this.p); this.p += 2; return v; }
  u16() { const v = this.b.readUInt16LE(this.p); this.p += 2; return v; }
  i32() { const v = this.b.readInt32LE(this.p); this.p += 4; return v; }
  u32() { const v = this.b.readUInt32LE(this.p); this.p += 4; return v; }
  i64() { const v = Number(this.b.readBigInt64LE(this.p)); this.p += 8; return v; }
  f32() { const v = this.b.readFloatLE(this.p); this.p += 4; return v; }
  f64() { const v = this.b.readDoubleLE(this.p); this.p += 8; return v; }
  str() { const n = this.i32(); const s = this.b.toString("utf8", this.p, this.p + n); this.p += n; this.a(4); return s; }
}

const PRIM = {
  "SInt8": r => r.i8(), "UInt8": r => r.u8(), "bool": r => r.u8() !== 0, "char": r => r.u8(),
  "short": r => r.i16(), "SInt16": r => r.i16(), "unsigned short": r => r.u16(), "UInt16": r => r.u16(),
  "int": r => r.i32(), "SInt32": r => r.i32(), "unsigned int": r => r.u32(), "UInt32": r => r.u32(),
  "long long": r => r.i64(), "SInt64": r => r.i64(), "unsigned long long": r => r.i64(), "UInt64": r => r.i64(),
  "float": r => r.f32(), "double": r => r.f64()
};

function readValue(r, node) {
  const t = node.type;
  const kids = node.children || [];
  if (t === "string") return r.str();
  if (PRIM[t]) {
    const v = PRIM[t](r);
    if (node.meta & 0x4000) r.a(4);
    return v;
  }
  if (t === "TypedData" || t === "TypelessData") {
    const n = r.i32();
    r.p += n; r.a(4);
    return { __bytes: n };
  }
  const isArray = (t === "Array" || t === "vector") ||
    (kids.length === 2 && kids[0].type === "int" && (kids[0].name === "size" || kids[0].name === "Array"));
  if (isArray && kids.length >= 2) {
    const n = readValue(r, kids[0]);
    const elem = kids[kids.length - 1];
    const arr = [];
    for (let i = 0; i < n; i++) arr.push(readValue(r, elem));
    if (node.meta & 0x4000) r.a(4);
    return arr;
  }
  if ((t === "vector" || t === "Array") && kids.length === 1) return readValue(r, kids[0]);
  if (kids.length === 0) {
    const bs = node.byteSize;
    if (bs === 1) return r.u8();
    if (bs === 2) return r.i16();
    if (bs === 4) return r.i32();
    if (bs === 8) return r.i64();
    if (bs > 0 && bs < 4096) { const d = r.b.subarray(r.p, r.p + bs); r.p += bs; return { __raw: t, data: d }; }
    return r.str();
  }
  const o = {};
  for (const c of kids) o[c.name] = readValue(r, c);
  if (node.meta & 0x4000) r.a(4);
  return o;
}

const CLASS = { 1:"GameObject",4:"Transform",21:"Material",28:"Texture2D",43:"Mesh",48:"Shader",
  49:"TextAsset",74:"AnimationClip",83:"AudioClip",90:"Avatar",95:"Animator",114:"MonoBehaviour",
  115:"MonoScript",128:"Font",137:"SkinnedMeshRenderer",142:"AssetBundle",213:"Sprite",223:"Canvas",224:"RectTransform" };

function loadBundle(file) {
  const raw = fs.readFileSync(file);
  const ufs = parseUnityFS(raw);
  const sfNode = ufs.nodes.find(n => !/\.resS$/i.test(n.path)) || ufs.nodes[0];
  if (!sfNode) throw new Error("无 SerializedFile");
  const cab = ufs.data.subarray(sfNode.offset, sfNode.offset + sfNode.size);
  const sf = parseSF(cab);
  const tbl = parseObjects(cab, sf.tableStart, sf.typeCount);
  if (!tbl) throw new Error("对象表解析失败");
  return { raw, ufs, cab, sf, tbl };
}

function readObject(cab, sf, obj) {
  const type = sf.types[obj.typeID];
  if (!type) throw new Error("typeID 越界");
  const r = new Reader(cab, obj.off);
  return readValue(r, type.tree);
}

/* ---------- CLI ---------- */
const file = process.argv[2];
const argv = process.argv.slice(3);
if (!file) { console.log("用法: node a2u_parse.js <bundle> [--json out.json] [--dump pathID] [--selftest]"); process.exit(1); }

const { cab, sf, tbl, ufs } = loadBundle(file);

console.log(`== bundle ==`);
console.log(`  UnityFS v${ufs.format}  nodes=${ufs.nodes.length}`);
console.log(`== SerializedFile ==`);
console.log(`  v${sf.version} ${sf.unityVersion} platform=${sf.platform} typeTree=${sf.typeTreeEnabled}`);
console.log(`  types=${sf.typeCount} objects=${tbl.count} dataOffset=${tbl.dataOffset}`);
console.log(`== 类型 ==`);
sf.types.forEach((t, i) => console.log(`  [${i}] ${CLASS[t.classId] || "class" + t.classId} (${t.nodeCount} 节点)`));

const results = [];
console.log(`\n== 对象 ==`);
for (const o of tbl.recs) {
  const rec = { pathID: o.pathID, classID: sf.types[o.typeID].classId, class: CLASS[sf.types[o.typeID].classId] };
  try {
    const v = readObject(cab, sf, o);
    rec.value = v;
    let name = "";
    if (typeof v === "object" && v) {
      name = v.m_Name || v.m_ClassName || "";
      if (!name && v.m_GameObject) name = "";
    }
    rec.name = name;
    console.log(`  pathID=${String(o.pathID).padStart(8)} ${rec.class.padEnd(16)} ${name}`);
    if (argv.indexOf("--dump") >= 0) {
      const id = argv[argv.indexOf("--dump") + 1];
      if (String(o.pathID) === String(id)) console.log(JSON.stringify(v, null, 1));
    }
  } catch (e) {
    rec.err = e.message;
    console.log(`  pathID=${String(o.pathID).padStart(8)} ${rec.class.padEnd(16)} ✗ ${e.message.slice(0, 40)}`);
  }
  results.push(rec);
}

const jsonIdx = argv.indexOf("--json");
if (jsonIdx >= 0 && argv[jsonIdx + 1]) {
  const out = {
    file,
    bundle: { format: ufs.format, nodes: ufs.nodes.map(n => n.path) },
    sf: { version: sf.version, unityVersion: sf.unityVersion, platform: sf.platform, typeCount: sf.typeCount },
    types: sf.types.map(t => ({ classId: t.classId, name: CLASS[t.classId] || String(t.classId), nodes: t.nodeCount })),
    objects: results
  };
  fs.writeFileSync(argv[jsonIdx + 1], JSON.stringify(out, null, 1));
  console.log(`\nJSON → ${argv[jsonIdx + 1]}`);
}
