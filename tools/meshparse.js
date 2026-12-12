#!/usr/bin/env node
/* =============================================================================
 * meshparse.js — Unity Mesh 原始数据解析内核（CommonJS，零依赖）
 * 从 uma-asset/glb_multi_v2.mjs 的 meshData() (L52-148) 抽出，剥离 GLB 组装
 * 补齐 m_Shapes / m_BindPose / renderer↔material / GL 交错缓冲
 * ============================================================================= */
"use strict";

const fs = require("node:fs");
const path = require("node:path");

/* ── 1. 顶点通道格式表（Unity VertexFormat） ─────────────────────────────── */
const FMT = {
  0:  { name: "Float",   size: 4, kind: "float"   },
  1:  { name: "Float16", size: 2, kind: "half"    },
  2:  { name: "UNorm8",  size: 1, kind: "unorm8"  },
  3:  { name: "SNorm8",  size: 1, kind: "snorm8"  },
  4:  { name: "UNorm16", size: 2, kind: "unorm16" },
  5:  { name: "SNorm16", size: 2, kind: "snorm16" },
  6:  { name: "UInt8",   size: 1, kind: "uint8"   },
  7:  { name: "SInt8",   size: 1, kind: "sint8"   },
  8:  { name: "UInt16",  size: 2, kind: "uint16"  },
  9:  { name: "SInt16",  size: 2, kind: "sint16"  },
  10: { name: "UInt32",  size: 4, kind: "uint32"  },
  11: { name: "SInt32",  size: 4, kind: "sint32"  },
};
const fmtOf = (f) => FMT[f] || FMT[0];

const ROLE_BY_INDEX = [
  "position", "normal", "tangent", "color",
  "uv0", "uv1", "uv2", "uv3", "uv4", "uv5", "uv6", "uv7",
  "weights", "indices",
];

/* ── 2. Unity 内置 CommonString 表 ──────────────────────────────────────── */
const COMMON = {
  0:"AABB",5:"AnimationClip",19:"AnimationCurve",34:"AnimationState",49:"Array",55:"Base",
  60:"BitField",69:"bitset",76:"bool",81:"char",86:"ColorRGBA",96:"Component",106:"data",
  111:"deque",117:"double",124:"dynamic_array",138:"FastPropertyName",155:"first",161:"float",
  167:"Font",172:"GameObject",183:"Generic Mono",196:"GradientNEW",208:"GUID",213:"GUIStyle",
  222:"int",226:"list",231:"long long",241:"map",245:"Matrix4x4f",256:"MdFour",
  263:"MonoBehaviour",277:"MonoScript",288:"m_ByteSize",299:"m_Curve",307:"m_EditorClassIdentifier",
  331:"m_EditorHideFlags",349:"m_Enabled",359:"m_ExtensionPtr",374:"m_GameObject",387:"m_Index",
  395:"m_IsArray",405:"m_IsStatic",416:"m_MetaFlag",427:"m_Name",434:"m_ObjectHideFlags",
  452:"m_PrefabInternal",469:"m_PrefabParentObject",490:"m_Script",499:"m_StaticEditorFlags",
  519:"m_Type",526:"m_Version",536:"Object",543:"pair",548:"PPtr<Component>",564:"PPtr<GameObject>",
  581:"PPtr<Material>",596:"PPtr<MonoBehaviour>",616:"PPtr<MonoScript>",633:"PPtr<Object>",
  646:"PPtr<Prefab>",659:"PPtr<Sprite>",672:"PPtr<TextAsset>",688:"PPtr<Texture>",
  702:"PPtr<Texture2D>",718:"PPtr<Transform>",734:"Prefab",741:"Quaternionf",753:"Rectf",
  759:"RectInt",767:"RectOffset",778:"second",785:"set",789:"short",795:"size",800:"SInt16",
  807:"SInt32",814:"SInt64",821:"SInt8",827:"staticvector",840:"string",847:"TextAsset",
  857:"TextMesh",866:"Texture",874:"Texture2D",884:"Transform",894:"TypelessData",907:"UInt16",
  914:"UInt32",921:"UInt64",928:"UInt8",934:"unsigned int",947:"unsigned long long",
  966:"unsigned short",981:"vector",988:"Vector2f",997:"Vector3f",1006:"Vector4f",
  1015:"m_ScriptingClassIdentifier",1042:"Gradient",1051:"Type*",1057:"int2_storage",
  1070:"int3_storage",1083:"BoundsInt",1093:"m_CorrespondingSourceObject",1121:"m_PrefabInstance",
  1138:"m_PrefabAsset",1152:"FileSize",1161:"Hash128",
};
const commonName = (i) => (COMMON[i] !== undefined ? COMMON[i] : "#c" + i);

/* ── 3. bundle 解密（XOR，前 256 字节明文） ─────────────────────────────── */
const KEY_BASE = [0x53, 0x2b, 0x46, 0x31, 0xe4, 0xa7, 0xb9, 0x47, 0x3e, 0x7c, 0xfb];

function decryptBundle(data, key) {
  const kb = Buffer.alloc(8);
  let v = BigInt.asUintN(64, BigInt(key));
  for (let i = 0; i < 8; i++) { kb[i] = Number(v & 0xffn); v >>= 8n; }
  const ks = Buffer.alloc(88);
  for (let i = 0; i < 11; i++) for (let j = 0; j < 8; j++) ks[j + i * 8] = KEY_BASE[i] ^ kb[j];
  const out = Buffer.from(data);
  for (let i = 256; i < out.length; i++) out[i] ^= ks[i % 88];
  return out;
}

/* ── 4. LZ4 raw block ──────────────────────────────────────────────────── */
function lz4BlockDecode(src, outSize) {
  const out = Buffer.alloc(outSize);
  let ip = 0, op = 0;
  while (ip < src.length) {
    const token = src[ip++];
    let litLen = token >> 4;
    if (litLen === 15) { let b; do { b = src[ip++]; litLen += b; } while (b === 255); }
    if (litLen > 0) {
      if (ip + litLen > src.length || op + litLen > outSize) throw new Error("LZ4 literal overflow");
      src.copy(out, op, ip, ip + litLen); ip += litLen; op += litLen;
    }
    if (ip >= src.length) break;
    if (ip + 2 > src.length) throw new Error("LZ4 truncated offset");
    const offset = src[ip] | (src[ip + 1] << 8); ip += 2;
    if (offset === 0) throw new Error("LZ4 zero offset");
    let matchLen = token & 15;
    if (matchLen === 15) { let b; do { b = src[ip++]; matchLen += b; } while (b === 255); }
    matchLen += 4;
    if (offset > op) throw new Error("LZ4 bad offset " + offset + " > " + op);
    if (op + matchLen > outSize) throw new Error("LZ4 match overflow");
    const from = op - offset;
    for (let i = 0; i < matchLen; i++) out[op + i] = out[from + i];
    op += matchLen;
  }
  return { out, produced: op };
}

/* ── 5. UnityFS 容器 ──────────────────────────────────────────────────── */
function parseUnityFS(buf) {
  if (buf.toString("latin1", 0, 7) !== "UnityFS") throw new Error("not UnityFS");
  const format = buf.readUInt32BE(8);
  let sizeOff = -1;
  for (let o = 20; o <= 96 && o + 8 <= buf.length; o++) {
    if (Number(buf.readBigInt64BE(o)) === buf.length) { sizeOff = o; break; }
  }
  if (sizeOff < 0) throw new Error("UnityFS: size 锚点未找到");
  const compInfoSize = buf.readUInt32BE(sizeOff + 8);
  const uncompInfoSize = buf.readUInt32BE(sizeOff + 12);
  const flags = buf.readUInt32BE(sizeOff + 16);
  const headerEnd = sizeOff + 20;

  let ver = "", unityVer = "";
  try {
    const e1 = buf.indexOf(0, 12); ver = buf.toString("utf8", 12, e1);
    const e2 = buf.indexOf(0, e1 + 1); unityVer = buf.toString("utf8", e1 + 1, e2);
  } catch (e) {}

  const isAlign16 = (flags & 0x200) !== 0;
  const compType = flags & 0x3f;
  const infoStart = isAlign16 ? (headerEnd + 15) & ~15 : headerEnd;
  const infoRaw = buf.subarray(infoStart, infoStart + compInfoSize);
  let info;
  if (compType === 0) info = Buffer.from(infoRaw);
  else if (compType === 2 || compType === 3) info = lz4BlockDecode(infoRaw, uncompInfoSize).out;
  else throw new Error("UnityFS: 不支持的 compType " + compType);

  let q = 16;
  const blockCount = info.readUInt32BE(q); q += 4;
  const blocks = [];
  for (let i = 0; i < blockCount; i++) {
    const uSize = info.readUInt32BE(q); q += 4;
    const cSize = info.readUInt32BE(q); q += 4;
    const bFlags = info.readUInt16BE(q); q += 2;
    blocks.push({ uSize, cSize, flags: bFlags });
  }
  const nodeCount = info.readUInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nodeCount; i++) {
    const offset = Number(info.readBigInt64BE(q)); q += 8;
    const size = Number(info.readBigInt64BE(q)); q += 8;
    const nFlags = info.readUInt32BE(q); q += 4;
    const e = info.indexOf(0, q);
    const p = info.toString("utf8", q, e); q = e + 1;
    nodes.push({ offset, size, flags: nFlags, path: p });
  }
  const dataStart = isAlign16 ? (infoStart + compInfoSize + 15) & ~15 : infoStart + compInfoSize;
  const chunks = [];
  let cur = dataStart;
  for (const b of blocks) {
    const raw = buf.subarray(cur, cur + b.cSize); cur += b.cSize;
    const bComp = b.flags & 0x3f;
    if (bComp === 0) chunks.push(Buffer.from(raw));
    else if (bComp === 2 || bComp === 3) chunks.push(lz4BlockDecode(raw, b.uSize).out);
    else throw new Error("UnityFS: 不支持的 block comp " + bComp);
  }
  return { format, ver, unityVer, flags, compType, nodes, data: Buffer.concat(chunks) };
}

function extractNodes(u) {
  return u.nodes.map((n) => ({ path: n.path, bytes: u.data.subarray(n.offset, n.offset + n.size) }));
}

/* ── 6. TypeTree blob ─────────────────────────────────────────────────── */
function parseTypeTreeBlob(buf, p) {
  const rd16 = (o) => buf.readInt16LE(o);
  const rdU32 = (o) => buf.readUInt32LE(o);
  const rdI32 = (o) => buf.readInt32LE(o);
  const rdU64 = (o) => buf.readBigUInt64LE(o);

  const nodeCount = rdI32(p); p += 4;
  const strBufSize = rdI32(p); p += 4;
  const NODE = 32;
  const nodesStart = p;
  const strStart = p + nodeCount * NODE;
  const strBuf = buf.subarray(strStart, strStart + strBufSize);
  p = strStart + strBufSize;

  const readStr = (val) => {
    if ((val & 0x80000000) === 0) {
      const e = strBuf.indexOf(0, val);
      return strBuf.toString("utf8", val, e < 0 ? strBuf.length : e);
    }
    return "#common:" + (val & 0x7fffffff);
  };

  const flat = [];
  for (let i = 0; i < nodeCount; i++) {
    const o = nodesStart + i * NODE;
    flat.push({
      version: rd16(o), level: buf.readUInt8(o + 2), flags: buf.readUInt8(o + 3),
      type: readStr(rdU32(o + 4)), name: readStr(rdU32(o + 8)),
      byteSize: rdI32(o + 12), index: rdI32(o + 16), metaFlag: rdI32(o + 20),
      refHash: rdU64(o + 24),
    });
  }
  const root = { children: [] };
  const stack = [root];
  for (const n of flat) {
    while (stack.length > n.level + 1) stack.pop();
    const node = Object.assign({}, n, { children: [] });
    stack[stack.length - 1].children.push(node);
    stack.push(node);
  }
  return { nodeCount, strBufSize, end: p, tree: root.children[0] || root };
}

/* ── 7. TypeTree 驱动读取器 ───────────────────────────────────────────── */
function resolveName(node) {
  const n = node.name;
  return (typeof n === "string" && n.startsWith("#common:")) ? commonName(+n.slice(8)) : n;
}
function resolveType(node) {
  const t = node.type;
  return (typeof t === "string" && t.startsWith("#common:")) ? commonName(+t.slice(8)) : t;
}

class Reader {
  constructor(b, p) { this.b = b; this.p = p; }
  need(n) { if (this.p + n > this.b.length) throw new Error("越界读 @" + this.p + "+" + n + " / " + this.b.length); }
  align(n) { n = n || 4; this.p = (this.p + n - 1) & ~(n - 1); }
  u8()  { this.need(1); const v = this.b.readUInt8(this.p);   this.p += 1; return v; }
  i8()  { this.need(1); const v = this.b.readInt8(this.p);    this.p += 1; return v; }
  i16() { this.need(2); const v = this.b.readInt16LE(this.p);  this.p += 2; return v; }
  u16() { this.need(2); const v = this.b.readUInt16LE(this.p); this.p += 2; return v; }
  i32() { this.need(4); const v = this.b.readInt32LE(this.p);  this.p += 4; return v; }
  u32() { this.need(4); const v = this.b.readUInt32LE(this.p); this.p += 4; return v; }
  i64() { this.need(8); const v = Number(this.b.readBigInt64LE(this.p)); this.p += 8; return v; }
  f32() { this.need(4); const v = this.b.readFloatLE(this.p);  this.p += 4; return v; }
  f64() { this.need(8); const v = this.b.readDoubleLE(this.p); this.p += 8; return v; }
  str() { const n = this.i32(); this.need(n); const s = this.b.toString("utf8", this.p, this.p + n); this.p += n; this.align(4); return s; }
}

const INT_READ = {
  "SInt8": (r) => r.i8(), "UInt8": (r) => r.u8(), "bool": (r) => r.u8() !== 0, "char": (r) => r.u8(),
  "short": (r) => r.i16(), "SInt16": (r) => r.i16(), "unsigned short": (r) => r.u16(), "UInt16": (r) => r.u16(),
  "int": (r) => r.i32(), "SInt32": (r) => r.i32(), "unsigned int": (r) => r.u32(), "UInt32": (r) => r.u32(),
  "long long": (r) => r.i64(), "SInt64": (r) => r.i64(), "unsigned long long": (r) => r.i64(), "UInt64": (r) => r.i64(),
  "float": (r) => r.f32(), "double": (r) => r.f64(),
};
const STRUCT_FAST = { "Vector2f": 8, "Vector3f": 12, "Vector4f": 16, "Quaternionf": 16, "Matrix4x4f": 64, "ColorRGBA": 4 };

function readNode(r, node, depth) {
  depth = depth || 0;
  if (depth > 64) throw new Error("TypeTree 递归过深");
  const t = resolveType(node);
  const kids = node.children || [];
  if (t === "string") return r.str();
  if (INT_READ[t]) { const v = INT_READ[t](r); if (node.metaFlag & 0x4000) r.align(4); return v; }
  if (t === "TypedData" || t === "TypelessData") {
    const n = r.i32(); r.need(n);
    const d = r.b.subarray(r.p, r.p + n);
    r.p += n; r.align(4);
    return d;
  }
  if ((t === "vector" || t === "Array") && kids.length === 1) return readNode(r, kids[0], depth + 1);
  if (t === "Array" || (kids.length === 2 && resolveType(kids[0]) === "int" && resolveName(kids[0]) === "size")) {
    const n = readNode(r, kids[0], depth + 1);
    const arr = new Array(Math.max(0, n));
    for (let i = 0; i < n; i++) arr[i] = readNode(r, kids[1], depth + 1);
    if (node.metaFlag & 0x4000) r.align(4);
    return arr;
  }
  if (kids.length === 0 && STRUCT_FAST[t] > 0) {
    const sz = STRUCT_FAST[t];
    r.need(sz);
    const d = r.b.subarray(r.p, r.p + sz);
    r.p += sz;
    if (node.metaFlag & 0x4000) r.align(4);
    return { __raw: t, data: d };
  }
  if (kids.length === 0) {
    const bs = node.byteSize;
    if (bs === 1) return r.u8();
    if (bs === 2) return r.i16();
    if (bs === 4) return r.i32();
    if (bs === 8) return r.i64();
    if (bs > 0) { r.need(bs); const d = r.b.subarray(r.p, r.p + bs); r.p += bs; return d; }
    return r.str();
  }
  const o = {};
  for (const c of kids) o[resolveName(c)] = readNode(r, c, depth + 1);
  return o;
}

/* ── 8. SerializedFile 对象表 ─────────────────────────────────────────── */
function parseSerializedFile(buf) {
  let p = 48;
  const e1 = buf.indexOf(0, p);
  if (e1 < 0) throw new Error("SF: unityVersion 未终止");
  p = e1 + 1;
  const targetPlatform = buf.readInt32LE(p); p += 4;
  const enableTypeTree = buf.readUInt8(p) !== 0; p += 1;
  const typeCount = buf.readInt32LE(p); p += 4;
  if (typeCount < 0 || typeCount > 8192) throw new Error("SF: typeCount 异常 " + typeCount);

  const types = [];
  for (let i = 0; i < typeCount; i++) {
    const classID = buf.readInt32LE(p); p += 4;
    p += 3;
    if (classID === 114) p += 16;
    p += 16;
    let tree = null;
    if (enableTypeTree) {
      const r = parseTypeTreeBlob(buf, p);
      tree = r.tree; p = r.end;
      const dc = buf.readInt32LE(p); p += 4 + dc * 4;
    }
    types.push({ classID, tree });
  }

  const objectCount = buf.readInt32LE(p); p += 4;
  if (objectCount < 0 || objectCount > 1e7) throw new Error("SF: objectCount 异常 " + objectCount);
  const objects = [];
  for (let i = 0; i < objectCount; i++) {
    p = (p + 3) & ~3;
    const pathID = Number(buf.readBigInt64LE(p));
    const byteStart = Number(buf.readBigInt64LE(p + 8));
    const byteSize = buf.readUInt32LE(p + 16);
    const typeID = buf.readUInt32LE(p + 20);
    p += 24;
    const t = types[typeID];
    objects.push({ pathID, byteStart, byteSize, typeID, classID: t ? t.classID : -1, tree: t ? t.tree : null });
  }
  return { dataOffset: Number(buf.readBigUInt64BE(32)), enableTypeTree, targetPlatform, types, objects };
}

function readObject(cab, sf, obj) {
  if (!obj.tree) throw new Error("对象 pathID=" + obj.pathID + " (classID " + obj.classID + ") 没有 TypeTree");
  return readNode(new Reader(cab, sf.dataOffset + obj.byteStart), obj.tree, 0);
}

const pidOf = (p) => (typeof p === "number" ? p : (p && p.m_PathID != null ? p.m_PathID : (p && p.pathID) || 0));


/* ── 9. 通用小工具 ──────────────────────────────────────────────────────── */
function toBuffer(v) {
  if (!v) return null;
  if (Buffer.isBuffer(v)) return v;
  if (v instanceof Uint8Array) return Buffer.from(v.buffer, v.byteOffset, v.byteLength);
  if (Array.isArray(v)) return Buffer.from(v);
  if (v.data) return toBuffer(v.data);
  return null;
}
function numOf(v) {
  if (typeof v === "number") return v;
  if (v && v.data && typeof v.data.readUInt32LE === "function") return v.data.readUInt32LE(0);
  const n = Number(v);
  return Number.isFinite(n) ? n : NaN;
}
const safeName = (s) => String(s == null ? "mesh" : s).replace(/[^A-Za-z0-9_.-]+/g, "_").slice(0, 80);
const fmtNum = (x) => (Number.isFinite(x) ? String(Math.round(x * 1e6) / 1e6) : "0");

function h2f(h) {
  const s = (h >> 15) & 1, e = (h >> 10) & 0x1f, f = h & 0x3ff;
  if (e === 0) return (s ? -1 : 1) * Math.pow(2, -14) * (f / 1024);
  if (e === 31) return f ? NaN : (s ? -Infinity : Infinity);
  return (s ? -1 : 1) * Math.pow(2, e - 15) * (1 + f / 1024);
}

const KIND_READ = {
  float:   (d, p) => d.readFloatLE(p),
  half:    (d, p) => h2f(d.readUInt16LE(p)),
  unorm8:  (d, p) => d.readUInt8(p) / 255,
  snorm8:  (d, p) => Math.max(d.readInt8(p) / 127, -1),
  unorm16: (d, p) => d.readUInt16LE(p) / 65535,
  snorm16: (d, p) => Math.max(d.readInt16LE(p) / 32767, -1),
  uint8:   (d, p) => d.readUInt8(p),
  sint8:   (d, p) => d.readInt8(p),
  uint16:  (d, p) => d.readUInt16LE(p),
  sint16:  (d, p) => d.readInt16LE(p),
  uint32:  (d, p) => d.readUInt32LE(p),
  sint32:  (d, p) => d.readInt32LE(p),
};

/* ── 10. 通道 / 布局（核心） ────────────────────────────────────────────── */
function normalizeChan(c) {
  if (!c || typeof c !== "object") return null;
  const stream = numOf(c.stream), offset = numOf(c.offset);
  const format = numOf(c.format), dimension = numOf(c.dimension);
  if ([stream, offset, format, dimension].some((v) => !Number.isFinite(v))) return null;
  return { stream: stream | 0, offset: offset | 0, format: format | 0, dimension: dimension | 0 };
}

function classifyChannels(chans, warnings) {
  const roles = chans.map((_, i) => ROLE_BY_INDEX[i] || ("extra" + i));
  if (chans.length && chans[0].dimension !== 3) {
    const alt = chans.findIndex((c) => c.dimension === 3 && (c.format === 0 || c.format === 1));
    if (alt > 0) {
      warnings.push("通道 0 维度=" + chans[0].dimension + "（不是 Position），改用通道 " + alt);
      roles[alt] = "position"; roles[0] = "unknown0";
    }
  }
  if (chans.length > 12 && chans[12].dimension < 4) warnings.push("通道 12（权重）维度 < 4");
  if (chans.length > 13 && chans[13].dimension < 4) warnings.push("通道 13（骨骼索引）维度 < 4");
  return roles;
}

function channelStrides(chans) {
  const s = {};
  for (const c of chans) {
    const f = fmtOf(c.format);
    const need = c.offset + c.dimension * f.size;
    s[c.stream] = Math.max(s[c.stream] || 0, need);
  }
  return s;
}

const ROLE_TEST = {
  position: (v) => v.every((x) => Number.isFinite(x) && Math.abs(x) < 1e5),
  normal:   (v) => { const l = Math.hypot(v[0], v[1], v[2]); return l > 0.5 && l < 1.5; },
  tangent:  (v) => { const l = Math.hypot(v[0], v[1], v[2]); return l > 0.5 && l < 1.5 && Math.abs(v[3]) <= 1.05; },
  color:    (v) => v.every((x) => x >= -0.02 && x <= 1.02),
  weights:  (v) => v.every((x) => x >= -0.01 && x <= 1.01) && Math.abs(v.reduce((a, b) => a + b, 0) - 1) < 0.03,
  indices:  (v) => v.every((x) => Number.isInteger(x) && x >= 0 && x < 4096),
};
for (let i = 0; i < 8; i++) ROLE_TEST["uv" + i] = (v) => v.every((x) => x >= -0.05 && x <= 1.05);

function scoreStream(data, group, base, stride, count) {
  const lim = Math.min(count, 400);
  if (!lim || stride <= 0 || base < 0) return -1;
  if (base + stride * lim > data.length) return -1;
  const usable = group.filter((g) => ROLE_TEST[g.role]);
  if (!usable.length) return -1;
  let pass = 0;
  try {
    for (let v = 0; v < lim; v++) {
      const vb = base + v * stride;
      let ok = true;
      for (const g of usable) {
        const f = fmtOf(g.ch.format);
        const rd = KIND_READ[f.kind];
        const vals = [];
        for (let d = 0; d < g.ch.dimension; d++) vals.push(rd(data, vb + g.ch.offset + d * f.size));
        if (!ROLE_TEST[g.role](vals, g.ch)) { ok = false; break; }
      }
      if (ok) pass++;
    }
  } catch (e) { return -1; }
  return pass / lim;
}

/**
 * 选 stream 基址。
 * 主判据 = 总长与 m_DataSize 精确闭合；次判据 = 通道内容打分。
 */
function chooseLayout(data, chanRoles, strides, count, dataSize) {
  const streams = Object.keys(strides).map(Number).sort((a, b) => a - b);
  const groups = new Map();
  for (const g of chanRoles) {
    if (!groups.has(g.ch.stream)) groups.set(g.ch.stream, []);
    groups.get(g.ch.stream).push(g);
  }
  const optsFor = (i, prevEnd) => {
    if (i === 0) return [0];
    const set = [prevEnd];
    for (const a of [4, 16]) { const al = Math.ceil(prevEnd / a) * a; if (al !== prevEnd) set.push(al); }
    return Array.from(new Set(set));
  };
  let best = null;
  const walk = (i, prevEnd, base, scoreAcc) => {
    if (i === streams.length) {
      const slack = dataSize - prevEnd;
      const bucket = slack === 0 ? 4 : (slack > 0 && slack < 16 ? 3 : (slack > 0 ? 2 : 0));
      const key = bucket * 1000 + scoreAcc * 100 - prevEnd * 1e-6;
      if (!best || key > best.key) {
        const b2 = {};
        for (const k of Object.keys(base)) b2[k] = base[k];
        best = { key, base: b2, totalEnd: prevEnd, slack, bucket, score: scoreAcc };
      }
      return;
    }
    const s = streams[i], stride = strides[s] || 0;
    if (!stride) { base[s] = prevEnd; walk(i + 1, prevEnd, base, scoreAcc); delete base[s]; return; }
    for (const b of optsFor(i, prevEnd)) {
      if (b + stride * count > data.length) continue;
      const sc = scoreStream(data, groups.get(s) || [], b, stride, count);
      base[s] = b;
      walk(i + 1, b + stride * count, base, scoreAcc + Math.max(sc, 0));
    }
    delete base[s];
  };
  walk(0, 0, {}, 0);
  return best || { base: {}, totalEnd: 0, slack: dataSize, bucket: 0, score: -1, key: -1 };
}

function decodeChannel(data, ch, base, stride, count) {
  const f = fmtOf(ch.format);
  const rd = KIND_READ[f.kind];
  const dim = ch.dimension;
  const lastByte = base + Math.max(0, count - 1) * stride + ch.offset + dim * f.size;
  if (count > 0 && lastByte > data.length) {
    throw new Error("通道越界: base=" + base + " stride=" + stride + " off=" + ch.offset +
      " dim=" + dim + " size=" + f.size + " 上限=" + data.length + " 需要=" + lastByte);
  }
  const out = new Float32Array(count * dim);
  for (let i = 0; i < count; i++) {
    const vb = base + i * stride + ch.offset;
    for (let d = 0; d < dim; d++) out[i * dim + d] = rd(data, vb + d * f.size);
  }
  return out;
}

/* ── 11. 索引缓冲 / SubMesh ─────────────────────────────────────────────── */
function readIndexBuffer(mesh, vertexCount, warnings) {
  const raw = toBuffer(mesh.m_IndexBuffer);
  const subsIn = Array.isArray(mesh.m_SubMeshes) ? mesh.m_SubMeshes : [];
  if (!raw || !raw.length) return { raw: null, indexSize: 2, subs: subsIn };

  let indexSize = 0;
  const want = numOf(mesh.m_IndexFormat);
  if (want === 0) indexSize = 2;
  else if (want === 1 || want === 4) indexSize = 4;
  if (!indexSize) {
    const total = subsIn.reduce((a, s) => a + (numOf(s.indexCount) || 0), 0);
    if (total > 0) {
      const d2 = Math.abs(raw.length - total * 2);
      const d4 = Math.abs(raw.length - total * 4);
      indexSize = d4 < d2 ? 4 : (d2 < d4 ? 2 : (vertexCount <= 65535 ? 2 : 4));
    } else {
      indexSize = vertexCount <= 65535 ? 2 : 4;
    }
  }
  if (indexSize === 2 && vertexCount > 65535) warnings.push("索引 16 位但顶点数 " + vertexCount + " > 65535");
  return { raw, indexSize, subs: subsIn };
}

function buildSubMeshes(mesh, idxPack, vertexCount, warnings) {
  const raw = idxPack.raw, indexSize = idxPack.indexSize, subs = idxPack.subs;
  const list = [], chunks = [];
  if (!raw) return { subMeshes: [], indices: new Uint32Array(0) };

  let cursor = 0, outStart = 0;
  subs.forEach((s, i) => {
    const indexCount = Math.max(0, numOf(s.indexCount) | 0);
    let firstByte = numOf(s.firstByte);
    if (!Number.isFinite(firstByte)) firstByte = cursor * indexSize;
    cursor += indexCount;

    const idx = new Uint32Array(indexCount);
    const maxOff = firstByte + indexCount * indexSize;
    if (maxOff > raw.length) warnings.push("submesh[" + i + "] 索引区越界 (" + maxOff + " > " + raw.length + ")");
    for (let k = 0; k < indexCount; k++) {
      const off = firstByte + k * indexSize;
      if (off + indexSize > raw.length) break;
      idx[k] = indexSize === 4 ? raw.readUInt32LE(off) : raw.readUInt16LE(off);
    }

    let max = 0;
    for (let k = 0; k < indexCount; k++) if (idx[k] > max) max = idx[k];
    const bv0 = numOf(s.baseVertex);
    const bv = Number.isFinite(bv0) ? (bv0 | 0) : 0;
    let applied = false;
    if (bv > 0 && max >= vertexCount && max + bv < vertexCount) {
      for (let k = 0; k < indexCount; k++) idx[k] += bv;
      applied = true;
      warnings.push("submesh[" + i + "] 应用 baseVertex=" + bv + " 才落在合法范围");
    }

    const topo0 = numOf(s.topology);
    const topology = Number.isFinite(topo0) ? (topo0 | 0) : 0;
    chunks.push(idx);
    list.push({
      indexStart: outStart,
      indexCount,
      materialIndex: i,
      firstByte,
      topology,
      baseVertex: bv,
      baseVertexApplied: applied,
    });
    outStart += indexCount;
  });

  const indices = new Uint32Array(outStart);
  let o = 0;
  for (const c of chunks) { indices.set(c, o); o += c.length; }
  return { subMeshes: list, indices };
}


/* ── 12. BlendShape（表情） ─────────────────────────────────────────────── */
function readBlendShapes(mesh, vertexCount, warnings) {
  const d = mesh && mesh.m_Shapes;
  if (!d) return [];
  const verts = Array.isArray(d.m_Vertices) ? d.m_Vertices : [];
  const shapes = Array.isArray(d.m_Shapes) ? d.m_Shapes : [];
  const chans = Array.isArray(d.m_Channels) ? d.m_Channels : [];
  const weights = Array.isArray(d.m_FullWeights) ? d.m_FullWeights : [];
  if (!verts.length || !shapes.length) return [];

  const out = [];
  for (let si = 0; si < shapes.length; si++) {
    const sh = shapes[si], ch = chans[si] || {};
    const firstVertex = numOf(sh.firstVertex) | 0;
    const vc = numOf(sh.vertexCount) | 0;
    const frameCount = Math.max(1, numOf(ch.frameCount) | 0 || 1);
    const frameIndex = numOf(ch.frameIndex) | 0 || 0;
    const name = String(ch.name != null ? ch.name : (sh.m_Name != null ? sh.m_Name : "shape" + si));
    if (!vc) continue;

    const frames = [];
    for (let f = 0; f < frameCount; f++) {
      const dPos = new Float32Array(vc * 3);
      const dNrm = sh.hasNormals ? new Float32Array(vc * 3) : null;
      const dTan = sh.hasTangents ? new Float32Array(vc * 3) : null;
      const base = firstVertex + f * vc;
      for (let v = 0; v < vc; v++) {
        const e = verts[base + v];
        if (!e) break;
        const V = e.vertex || e.m_Vertex, N = e.normal || e.m_Normal, T = e.tangent || e.m_Tangent;
        const vr = V && (V.data || V), nr = N && (N.data || N), tr = T && (T.data || T);
        if (vr && typeof vr.readFloatLE === "function") {
          dPos[v * 3] = vr.readFloatLE(0); dPos[v * 3 + 1] = vr.readFloatLE(4); dPos[v * 3 + 2] = vr.readFloatLE(8);
        } else if (V && typeof V === "object") {
          dPos[v * 3] = numOf(V.x) || 0; dPos[v * 3 + 1] = numOf(V.y) || 0; dPos[v * 3 + 2] = numOf(V.z) || 0;
        }
        if (dNrm && nr && typeof nr.readFloatLE === "function") {
          dNrm[v * 3] = nr.readFloatLE(0); dNrm[v * 3 + 1] = nr.readFloatLE(4); dNrm[v * 3 + 2] = nr.readFloatLE(8);
        }
        if (dTan && tr && typeof tr.readFloatLE === "function") {
          dTan[v * 3] = tr.readFloatLE(0); dTan[v * 3 + 1] = tr.readFloatLE(4); dTan[v * 3 + 2] = tr.readFloatLE(8);
        }
      }
      const w0 = numOf(weights[frameIndex + f]);
      frames.push({
        weight: Number.isFinite(w0) ? w0 : 100,
        deltaPositions: dPos, deltaNormals: dNrm, deltaTangents: dTan,
      });
    }
    out.push({ name, nameHash: numOf(ch.nameHash) || 0, frameCount, vertexCount: vc, frames });
  }
  if (!out.length) warnings.push("m_Shapes 非空但没解出 shape");
  return out;
}

/* ── 13. BindPose / m_Skin ──────────────────────────────────────────────── */
function readMatrix4x4Array(v) {
  if (!Array.isArray(v) || !v.length) return null;
  const out = new Float32Array(v.length * 16);
  for (let i = 0; i < v.length; i++) {
    const e = v[i];
    if (e && typeof e === "object" && "e00" in e) {
      for (let r = 0; r < 4; r++) for (let c = 0; c < 4; c++) out[i * 16 + r * 4 + c] = numOf(e["e" + r + c]) || 0;
      continue;
    }
    const b = toBuffer(e && e.data ? e.data : e);
    if (!b || b.length < 64) continue;
    for (let k = 0; k < 16; k++) out[i * 16 + k] = b.readFloatLE(k * 4);
  }
  return out;
}

function readSkin(mesh) {
  const skin = mesh && mesh.m_Skin;
  if (!Array.isArray(skin) || !skin.length) return null;
  const w = new Float32Array(skin.length * 4), j = new Uint32Array(skin.length * 4);
  for (let i = 0; i < skin.length; i++) {
    const e = skin[i] || {};
    const vals = [];
    for (const k of Object.keys(e)) {
      const v = e[k];
      if (typeof v === "number") vals.push(v);
      else { const b = toBuffer(v && v.data ? v.data : v); if (b && b.length === 4) vals.push(b.readFloatLE(0)); }
    }
    for (let s = 0; s < 4; s++) {
      w[i * 4 + s] = Number.isFinite(vals[s]) ? vals[s] : 0;
      j[i * 4 + s] = Math.max(0, Math.round(vals[4 + s] || 0));
    }
  }
  return { boneWeights: w, boneIndices: j };
}

/* ── 14. AABB ───────────────────────────────────────────────────────────── */
function vec3(v) {
  if (!v) return null;
  if (Array.isArray(v) && v.length >= 3) return [numOf(v[0]), numOf(v[1]), numOf(v[2])];
  if (typeof v === "object" && "x" in v) return [numOf(v.x), numOf(v.y), numOf(v.z)];
  const b = toBuffer(v && v.data ? v.data : v);
  if (b && b.length >= 12) return [b.readFloatLE(0), b.readFloatLE(4), b.readFloatLE(8)];
  return null;
}
function readAABB(a) {
  if (!a) return null;
  if (Buffer.isBuffer(a) || a instanceof Uint8Array) {
    const b = Buffer.from(a);
    if (b.length < 24) return null;
    return {
      center: [b.readFloatLE(0), b.readFloatLE(4), b.readFloatLE(8)],
      extent: [b.readFloatLE(12), b.readFloatLE(16), b.readFloatLE(20)],
    };
  }
  const center = vec3(a.m_Center), extent = vec3(a.m_Extent);
  return (center && extent) ? { center, extent } : null;
}

/* ── 15. m_CompressedMesh 兜底 ──────────────────────────────────────────── */
function unpackBits(bytes, bitSize, n, normalize) {
  const out = new Float32Array(n);
  if (bitSize <= 0 || !bytes) return out;
  const denom = normalize ? (Math.pow(2, bitSize) - 1) : 1;
  const totalBits = bytes.length * 8;
  let bitPos = 0;
  for (let i = 0; i < n; i++) {
    if (bitPos + bitSize > totalBits) break;
    let v = 0;
    for (let b = 0; b < bitSize; b++) { const p = bitPos + b; v |= ((bytes[p >> 3] >> (p & 7)) & 1) << b; }
    bitPos += bitSize;
    out[i] = (v >>> 0) / denom;
  }
  return out;
}

function decodeCompressedMesh(mesh, count, warnings) {
  const cm = mesh && mesh.m_CompressedMesh;
  const pv = cm && cm.m_Vertices;
  if (!pv) return null;
  const nItems = numOf(pv.m_NumItems) | 0;
  const bytes = toBuffer(pv.m_Data);
  if (!nItems || !bytes) return null;
  const bits = numOf(pv.m_BitSize) | 0;
  const uv = unpackBits(bytes, bits, Math.min(nItems, count * 3), true);

  const box = readAABB(mesh.m_LocalAABB) || { center: [0, 0, 0], extent: [1, 1, 1] };
  const mn = [box.center[0] - box.extent[0], box.center[1] - box.extent[1], box.center[2] - box.extent[2]];
  const mx = [box.center[0] + box.extent[0], box.center[1] + box.extent[1], box.center[2] + box.extent[2]];
  const positions = new Float32Array(count * 3);
  for (let i = 0; i < count; i++) {
    for (let d = 0; d < 3; d++) positions[i * 3 + d] = mn[d] + uv[i * 3 + d] * (mx[d] - mn[d]);
  }

  let normals = null;
  const pn = cm.m_Normals;
  if (pn && numOf(pn.m_NumItems) > 0) {
    const ns = unpackBits(toBuffer(pn.m_Data), numOf(pn.m_BitSize) | 0, count * 3, true);
    normals = new Float32Array(count * 3);
    for (let i = 0; i < count * 3; i++) normals[i] = ns[i] * 2 - 1;
  }

  const uvs = {};
  const pu = cm.m_UV;
  if (pu && numOf(pu.m_NumItems) > 0) {
    const arr = unpackBits(toBuffer(pu.m_Data), numOf(pu.m_BitSize) | 0, numOf(pu.m_NumItems) | 0, true);
    const chn = Math.max(1, Math.round(arr.length / (count * 2)));
    for (let c = 0; c < chn; c++) {
      const dst = new Float32Array(count * 2);
      for (let v = 0; v < count; v++) {
        const src = (v * chn + c) * 2;
        dst[v * 2] = arr[src] || 0; dst[v * 2 + 1] = arr[src + 1] || 0;
      }
      uvs[String(c)] = dst;
    }
  }

  const pw = cm.m_Weights, pj = cm.m_BoneIndices;
  let boneWeights = null, boneIndices = null;
  if (pw && numOf(pw.m_NumItems) > 0) {
    const w = unpackBits(toBuffer(pw.m_Data), numOf(pw.m_BitSize) | 0, count * 4, true);
    boneWeights = new Float32Array(count * 4);
    for (let v = 0; v < count; v++) {
      let s = 0;
      for (let k = 0; k < 4; k++) s += w[v * 4 + k];
      for (let k = 0; k < 4; k++) boneWeights[v * 4 + k] = s > 1e-6 ? w[v * 4 + k] / s : 0;
    }
  }
  if (pj && numOf(pj.m_NumItems) > 0) {
    const j = unpackBits(toBuffer(pj.m_Data), numOf(pj.m_BitSize) | 0, count * 4, false);
    boneIndices = new Uint32Array(count * 4);
    for (let i = 0; i < count * 4; i++) boneIndices[i] = Math.max(0, Math.round(j[i]));
  }

  const mn2 = [Infinity, Infinity, Infinity], mx2 = [-Infinity, -Infinity, -Infinity];
  for (let i = 0; i < count; i++) for (let d = 0; d < 3; d++) {
    const x = positions[i * 3 + d];
    if (x < mn2[d]) mn2[d] = x;
    if (x > mx2[d]) mx2[d] = x;
  }
  const tol = Math.max(0.02, 0.02 * Math.max(box.extent[0], box.extent[1], box.extent[2]));
  for (let d = 0; d < 3; d++) {
    if (Math.abs(mn2[d] - mn[d]) > tol || Math.abs(mx2[d] - mx[d]) > tol) {
      warnings.push("压缩网格解码后包围盒与 m_LocalAABB 不符（位流可能解错）");
      break;
    }
  }
  warnings.push("走的是 m_CompressedMesh 兜底路径（本批资源未验证）");
  return { positions, normals, uvs, boneWeights, boneIndices, bits };
}

/* ── 16. 自校验四件套 ──────────────────────────────────────────────────── */
function checkVertexBytes(layout, chans, count, dataSize, dataLen) {
  const expected = dataSize, actual = layout.totalEnd, slack = expected - actual;
  let level = "fail", note = "";
  if (slack === 0) { level = "pass"; note = "精确闭合"; }
  else if (slack > 0 && slack < 16) { level = "warn"; note = "尾部 " + slack + "B 填充"; }
  else if (slack < 0) { level = "fail"; note = "超出 " + (-slack) + "B"; }
  else { level = "fail"; note = "缺 " + slack + "B"; }
  return {
    level, note, expected, actual, slack, dataLen,
    perStream: Object.keys(layout.strides).map(Number).sort((a, b) => a - b).map((s) => ({
      stream: s, base: layout.base[s] || 0, stride: layout.strides[s], bytes: layout.strides[s] * count,
    })),
    channelBytes: chans.reduce((a, c) => a + c.dimension * fmtOf(c.format).size, 0),
  };
}

function checkIndexRange(indices, subMeshes, vertexCount) {
  let max = 0, bad = 0;
  for (let i = 0; i < indices.length; i++) {
    if (indices[i] > max) max = indices[i];
    if (indices[i] >= vertexCount) bad++;
  }
  return { level: bad === 0 ? "pass" : "fail", max, bad, vertexCount };
}

function checkWeights(boneWeights, count, tol) {
  tol = tol || 0.01;
  if (!boneWeights) return { level: "skip", note: "无权重通道" };
  let bad = 0, unweighted = 0, maxDev = 0, sumDev = 0, sampled = 0;
  for (let i = 0; i < count; i++) {
    const s = boneWeights[i * 4] + boneWeights[i * 4 + 1] + boneWeights[i * 4 + 2] + boneWeights[i * 4 + 3];
    if (s < 1e-4) { unweighted++; continue; }
    const dev = Math.abs(s - 1);
    if (dev > maxDev) maxDev = dev;
    sumDev += dev; sampled++;
    if (dev > tol) bad++;
  }
  const level = sampled === 0 ? "skip" : (bad === 0 ? "pass" : (bad / sampled < 0.01 ? "warn" : "fail"));
  return { level, tol, bad, unweighted, sampled, maxDev, meanDev: sampled ? sumDev / sampled : 0 };
}

function checkBounds(positions, count, declared, tolAbs) {
  tolAbs = tolAbs || 0.01;
  if (!declared) return { level: "skip", note: "无 m_LocalAABB" };
  const mn = [Infinity, Infinity, Infinity], mx = [-Infinity, -Infinity, -Infinity];
  for (let i = 0; i < count; i++) for (let d = 0; d < 3; d++) {
    const x = positions[i * 3 + d];
    if (x < mn[d]) mn[d] = x;
    if (x > mx[d]) mx[d] = x;
  }
  const c = [0, 1, 2].map((d) => (mn[d] + mx[d]) / 2);
  const e = [0, 1, 2].map((d) => (mx[d] - mn[d]) / 2);
  const dc = [0, 1, 2].map((d) => Math.abs(c[d] - declared.center[d]));
  const de = [0, 1, 2].map((d) => Math.abs(e[d] - declared.extent[d]));
  const scale = Math.max(Math.abs(declared.extent[0]), Math.abs(declared.extent[1]), Math.abs(declared.extent[2]), 1e-6);
  const tol = Math.max(tolAbs, scale * 1e-3);
  const worst = Math.max(dc[0], dc[1], dc[2], de[0], de[1], de[2]);
  const level = worst <= tol ? "pass" : (worst <= tol * 10 ? "warn" : "fail");
  return { level, tol, worst, dCenter: dc, dExtent: de, computed: { center: c, extent: e }, declared };
}


/* ── 17. 主解析入口 ────────────────────────────────────────────────────── */
function parseMesh(mesh, opts) {
  opts = opts || {};
  const warnings = [];
  const name = String(mesh && mesh.m_Name != null ? mesh.m_Name : "(unnamed)");
  const vd = mesh && mesh.m_VertexData;
  if (!vd) throw new Error('Mesh "' + name + '": 缺少 m_VertexData');

  const count = Math.max(0, numOf(vd.m_VertexCount) | 0);
  const chansRaw = Array.isArray(vd.m_Channels) ? vd.m_Channels : [];
  const chans = chansRaw.map(normalizeChan).filter(Boolean);
  if (chans.length !== chansRaw.length) warnings.push("m_Channels " + chansRaw.length + " 项中有 " + (chansRaw.length - chans.length) + " 项无法解析");

  let data = toBuffer(vd._typelessdata);
  if (!data) {
    for (const k of Object.keys(vd)) {
      if (k === "m_CompressedMesh") continue;
      const b = toBuffer(vd[k]);
      if (b && b.length > 64) { data = b; warnings.push("_typelessdata 字段名为 m_VertexData." + k); break; }
    }
  }
  const dataSize = Math.max(0, numOf(vd.m_DataSize) | 0) || (data ? data.length : 0);

  const roles = classifyChannels(chans, warnings);
  const chanRoles = chans.map((ch, i) => ({ ch, role: roles[i], i }));
  const roleIndex = (r) => roles.indexOf(r);

  let positions = null, normals = null, tangents = null, colors = null;
  let boneWeights = null, boneIndices = null;
  const uvs = {};
  let layout = null, compressed = null;

  if (count > 0 && chans.length && data && data.length >= 8) {
    const strides = channelStrides(chans);
    layout = chooseLayout(data, chanRoles, strides, count, dataSize);
    layout.strides = strides;
    const readAt = (i) => {
      if (i < 0) return null;
      const ch = chans[i];
      return decodeChannel(data, ch, layout.base[ch.stream] || 0, strides[ch.stream] || 0, count);
    };

    const pi = roleIndex("position");
    if (pi < 0) throw new Error('Mesh "' + name + '": 找不到 Position 通道');
    positions = readAt(pi);
    const ni = roleIndex("normal");
    if (ni >= 0) normals = readAt(ni);
    const ti = roleIndex("tangent");
    if (ti >= 0) {
      const t = readAt(ti);
      if (t.length === count * 3) {
        tangents = new Float32Array(count * 4);
        for (let i = 0; i < count; i++) {
          tangents[i * 4] = t[i * 3]; tangents[i * 4 + 1] = t[i * 3 + 1];
          tangents[i * 4 + 2] = t[i * 3 + 2]; tangents[i * 4 + 3] = 1;
        }
        warnings.push("tangent 是 3 分量，w 补 1");
      } else tangents = t;
    }
    const ci = roleIndex("color");
    if (ci >= 0) colors = readAt(ci);
    for (let u = 0; u < 8; u++) {
      const ui = roleIndex("uv" + u);
      if (ui < 0) continue;
      const arr = readAt(ui);
      if (arr) uvs[String(u)] = chans[ui].dimension === 2 ? arr : arr.subarray(0, count * 2);
    }
    const wi = roleIndex("weights"), ji = roleIndex("indices");
    if (wi >= 0 && ji >= 0) {
      boneWeights = readAt(wi);
      const jf = readAt(ji);
      boneIndices = new Uint32Array(count * 4);
      for (let i = 0; i < count * 4; i++) boneIndices[i] = Math.max(0, Math.round(jf[i] || 0));
    }
  } else if (count > 0) {
    compressed = decodeCompressedMesh(mesh, count, warnings);
    if (!compressed) throw new Error('Mesh "' + name + '": 没有顶点数据');
    positions = compressed.positions; normals = compressed.normals;
    Object.assign(uvs, compressed.uvs || {});
    boneWeights = compressed.boneWeights; boneIndices = compressed.boneIndices;
  }
  if (count === 0 && !positions) positions = new Float32Array(0);

  const skin = readSkin(mesh);
  let skinSource = boneWeights ? "vbo" : "none";
  if (skin && skin.boneWeights.length === count * 4) {
    if (!boneWeights) { boneWeights = skin.boneWeights; boneIndices = skin.boneIndices; skinSource = "m_Skin"; }
    else skinSource = "vbo(m_Skin 一致)";
  }

  const idxPack = readIndexBuffer(mesh, count, warnings);
  const sub = buildSubMeshes(mesh, idxPack, count, warnings);
  const blendShapes = readBlendShapes(mesh, count, warnings);
  const bindPoseArr = readMatrix4x4Array(mesh.m_BindPose);
  const bindPoseCount = Array.isArray(mesh.m_BindPose) ? mesh.m_BindPose.length : 0;

  const declared = readAABB(mesh.m_LocalAABB);
  let bounds = declared;
  if (!bounds && count) {
    const mn = [Infinity, Infinity, Infinity], mx = [-Infinity, -Infinity, -Infinity];
    for (let i = 0; i < count; i++) for (let d = 0; d < 3; d++) {
      const x = positions[i * 3 + d];
      if (x < mn[d]) mn[d] = x;
      if (x > mx[d]) mx[d] = x;
    }
    bounds = { center: [0, 1, 2].map((d) => (mn[d] + mx[d]) / 2), extent: [0, 1, 2].map((d) => (mx[d] - mn[d]) / 2) };
  }

  const triangleCount = sub.subMeshes.reduce((a, s) => {
    if (s.topology === 0) return a + Math.floor(s.indexCount / 3);
    if (s.topology === 5) return a + Math.max(0, s.indexCount - 2);
    return a;
  }, 0);

  const entry = {
    name, vertexCount: count, triangleCount,
    positions, normals, tangents, uvs, colors, boneWeights, boneIndices,
    indices: sub.indices, subMeshes: sub.subMeshes, bounds,
    blendShapes, bindPose: bindPoseArr,
    meta: {
      channels: chanRoles.map((g) => ({
        index: g.i, role: g.role, stream: g.ch.stream, offset: g.ch.offset,
        format: g.ch.format, formatName: fmtOf(g.ch.format).name, dimension: g.ch.dimension,
      })),
      streams: layout ? Object.keys(layout.strides).length : 0,
      layout: layout ? (() => {
        const aligned = [];
        let prev = 0;
        for (const s of Object.keys(layout.strides).map(Number).sort((a, b) => a - b)) {
          const b = layout.base[s] || 0;
          if (b !== prev) aligned.push({ stream: s, raw: prev, chosen: b, delta: b - prev });
          prev = b + layout.strides[s] * count;
        }
        return {
          base: layout.base, strides: layout.strides, totalEnd: layout.totalEnd,
          dataSize, slack: layout.slack, exact: layout.slack === 0, score: layout.score, aligned,
        };
      })() : null,
      indexSize: idxPack.indexSize, skinSource,
      compressed: compressed ? { bits: compressed.bits } : null,
      bindPoseCount, warnings,
    },
    checks: {},
  };

  entry.checks.vertexBytes = layout
    ? checkVertexBytes(layout, chans, count, dataSize, data ? data.length : 0)
    : { level: "skip", note: "压缩网格路径" };
  entry.checks.indexRange = checkIndexRange(sub.indices, sub.subMeshes, count);
  entry.checks.weights = checkWeights(boneWeights, count, opts.weightTol);
  entry.checks.bounds = checkBounds(positions, count, declared, opts.boundsTol);
  entry.checks.failed = Object.keys(entry.checks).filter((k) => entry.checks[k] && entry.checks[k].level === "fail");
  entry.checks.warned = Object.keys(entry.checks).filter((k) => entry.checks[k] && entry.checks[k].level === "warn");
  entry.checks.ok = entry.checks.failed.length === 0;
  return entry;
}

/* ── 18. bundle 级 ─────────────────────────────────────────────────────── */
function openBundle(buf) {
  const ufs = parseUnityFS(buf);
  const nodes = extractNodes(ufs);
  const files = [];
  nodes.forEach((n, i) => {
    try { files.push({ index: i, path: n.path, bytes: n.bytes, sf: parseSerializedFile(n.bytes) }); }
    catch (e) {}
  });
  if (!files.length) throw new Error("bundle 里没有可解析的 SerializedFile");
  return { ufs, nodes, files };
}

function collectNames(cab, sf) {
  const goName = new Map(), matName = new Map();
  for (const o of sf.objects) {
    try {
      if (o.classID === 1) goName.set(o.pathID, readObject(cab, sf, o).m_Name);
      else if (o.classID === 21) matName.set(o.pathID, readObject(cab, sf, o).m_Name);
    } catch (e) {}
  }
  return { goName, matName };
}

function readRenderers(cab, sf, ctx) {
  const names = ctx || collectNames(cab, sf);
  const out = [];
  for (const o of sf.objects) {
    if (o.classID !== 23 && o.classID !== 137) continue;
    let r;
    try { r = readObject(cab, sf, o); } catch (e) { continue; }
    const mats = (Array.isArray(r.m_Materials) ? r.m_Materials : []).map((p) => {
      const id = pidOf(p);
      return { pathID: id, name: names.matName.has(id) ? names.matName.get(id) : null };
    });
    out.push({
      classID: o.classID, pathID: o.pathID,
      name: names.goName.get(pidOf(r.m_GameObject)) || null,
      meshPathID: pidOf(r.m_Mesh), materials: mats,
    });
  }
  return out;
}

function readBundleMeshes(buf, opts) {
  const bundle = openBundle(buf);
  const meshes = [], renderers = [];
  for (const f of bundle.files) {
    const rs = readRenderers(f.bytes, f.sf);
    renderers.push.apply(renderers, rs);
    const byMesh = new Map();
    for (const r of rs) if (!byMesh.has(r.meshPathID)) byMesh.set(r.meshPathID, r);

    for (const o of f.sf.objects) {
      if (o.classID !== 43) continue;
      let mObj;
      try { mObj = readObject(f.bytes, f.sf, o); }
      catch (e) { meshes.push({ pathID: o.pathID, error: String(e.message || e) }); continue; }
      let entry;
      try { entry = parseMesh(mObj, opts); }
      catch (e) { meshes.push({ pathID: o.pathID, name: mObj && mObj.m_Name, error: String(e.message || e) }); continue; }
      const r = byMesh.get(o.pathID);
      entry.pathID = o.pathID;
      entry.renderer = r ? { name: r.name, classID: r.classID, materials: r.materials } : null;
      entry.materials = r ? entry.subMeshes.map((s, i) => ({
        subMesh: i, indexStart: s.indexStart, indexCount: s.indexCount,
        material: r.materials[i] ? r.materials[i].name : null,
        materialPathID: r.materials[i] ? r.materials[i].pathID : null,
      })) : null;
      meshes.push(entry);
    }
  }
  return { ufs: bundle.ufs, files: bundle.files, meshes, renderers };
}

/* ── 19. GL 交错缓冲 ───────────────────────────────────────────────────── */
function interleaveForGL(mesh, opts) {
  opts = opts || {};
  const n = mesh.vertexCount;
  const hasPos = !!mesh.positions;
  const hasNrm = !!mesh.normals && opts.normals !== false;
  const hasTan = !!mesh.tangents && opts.tangents === true;
  const hasUv = !!(mesh.uvs && mesh.uvs["0"]) && opts.uvs !== false;
  const hasCol = !!mesh.colors && opts.colors !== false;
  const hasSkin = !!mesh.boneWeights && !!mesh.boneIndices && opts.skin !== false;

  let stride = 0;
  const attributes = {};
  const add = (name, size, type, normalized, bytes) => {
    attributes[name] = { offset: stride, size, type, normalized };
    stride += size * bytes;
  };
  if (hasPos) add("position", 3, 5126, false, 4);
  if (hasNrm) add("normal", 3, 5126, false, 4);
  if (hasTan) add("tangent", 4, 5126, false, 4);
  if (hasUv) add("uv0", 2, 5126, false, 4);
  if (hasCol) add("color", 4, 5121, true, 1);
  if (hasSkin) { add("joints", 4, 5123, false, 2); add("weights", 4, 5126, false, 4); }

  const buf = new ArrayBuffer(stride * Math.max(1, n));
  const dv = new DataView(buf);
  const P = mesh.positions, N = mesh.normals, T = mesh.tangents;
  const U = mesh.uvs && mesh.uvs["0"], C = mesh.colors, W = mesh.boneWeights, J = mesh.boneIndices;
  for (let v = 0; v < n; v++) {
    const o = v * stride;
    if (hasPos) { const a = attributes.position.offset;
      dv.setFloat32(o + a, P[v * 3], true); dv.setFloat32(o + a + 4, P[v * 3 + 1], true); dv.setFloat32(o + a + 8, P[v * 3 + 2], true); }
    if (hasNrm) { const a = attributes.normal.offset;
      dv.setFloat32(o + a, N[v * 3], true); dv.setFloat32(o + a + 4, N[v * 3 + 1], true); dv.setFloat32(o + a + 8, N[v * 3 + 2], true); }
    if (hasTan) { const a = attributes.tangent.offset;
      for (let k = 0; k < 4; k++) dv.setFloat32(o + a + k * 4, T[v * 4 + k], true); }
    if (hasUv) { const a = attributes.uv0.offset;
      dv.setFloat32(o + a, U[v * 2], true); dv.setFloat32(o + a + 4, U[v * 2 + 1], true); }
    if (hasCol) { const a = attributes.color.offset;
      for (let k = 0; k < 4; k++) dv.setUint8(o + a + k, Math.max(0, Math.min(255, Math.round((C[v * 4 + k] || 0) * 255)))); }
    if (hasSkin) { const aj = attributes.joints.offset, aw = attributes.weights.offset;
      for (let k = 0; k < 4; k++) {
        dv.setUint16(o + aj + k * 2, Math.min(65535, J[v * 4 + k] | 0), true);
        dv.setFloat32(o + aw + k * 4, W[v * 4 + k] || 0, true);
      } }
  }
  let maxIdx = 0;
  for (let i = 0; i < mesh.indices.length; i++) if (mesh.indices[i] > maxIdx) maxIdx = mesh.indices[i];
  return { buffer: buf, stride, attributes, vertexCount: n, indexType: maxIdx > 65535 ? 5125 : 5123 };
}

/* ── 20. OBJ 导出 ──────────────────────────────────────────────────────── */
function meshToOBJ(meshes, opts) {
  opts = opts || {};
  const arr = Array.isArray(meshes) ? meshes : [meshes];
  const flipV = !!opts.flipV;
  const L = ["# meshparse.js OBJ export"];
  let vBase = 0;
  for (const m of arr) {
    if (!m || !m.positions) continue;
    const n = m.vertexCount, P = m.positions, N = m.normals, U = m.uvs && m.uvs["0"];
    L.push("o " + safeName(m.name));
    for (let i = 0; i < n; i++) L.push("v " + fmtNum(P[i * 3]) + " " + fmtNum(P[i * 3 + 1]) + " " + fmtNum(P[i * 3 + 2]));
    if (U) for (let i = 0; i < n; i++) L.push("vt " + fmtNum(U[i * 2]) + " " + fmtNum(flipV ? 1 - U[i * 2 + 1] : U[i * 2 + 1]));
    if (N) for (let i = 0; i < n; i++) L.push("vn " + fmtNum(N[i * 3]) + " " + fmtNum(N[i * 3 + 1]) + " " + fmtNum(N[i * 3 + 2]));

    const face = (a, b, c) => {
      const A = a + vBase + 1, B = b + vBase + 1, C2 = c + vBase + 1;
      if (U && N) return "f " + A + "/" + A + "/" + A + " " + B + "/" + B + "/" + B + " " + C2 + "/" + C2 + "/" + C2;
      if (U) return "f " + A + "/" + A + " " + B + "/" + B + " " + C2 + "/" + C2;
      if (N) return "f " + A + "//" + A + " " + B + "//" + B + " " + C2 + "//" + C2;
      return "f " + A + " " + B + " " + C2;
    };

    for (let si = 0; si < m.subMeshes.length; si++) {
      const s = m.subMeshes[si], topo = s.topology || 0;
      if (topo !== 0 && topo !== 5) continue;
      const mm = m.materials && m.materials[si] && m.materials[si].material;
      L.push("g " + safeName(m.name) + "_sub" + si + (mm ? "_" + safeName(mm) : ""));
      const end = s.indexStart + s.indexCount;
      if (topo === 0) {
        for (let k = s.indexStart; k + 2 < end; k += 3) L.push(face(m.indices[k], m.indices[k + 1], m.indices[k + 2]));
      } else {
        for (let k = s.indexStart; k + 2 < end; k++) {
          const a = m.indices[k], b = m.indices[k + 1], c = m.indices[k + 2];
          L.push((k % 2) ? face(a, c, b) : face(a, b, c));
        }
      }
    }
    vBase += n;
  }
  return L.join("\n") + "\n";
}

/* ── 21. 报告 ──────────────────────────────────────────────────────────── */
const LVL = { pass: "✓", warn: "!", fail: "✗", skip: "-" };

function formatMeshReport(m) {
  if (m.error) return "  [失败] pathID=" + m.pathID + " name=" + (m.name || "?") + "\n    " + m.error;
  const L = [], meta = m.meta || {};
  L.push("  " + m.name);
  L.push("    顶点 " + m.vertexCount + "  三角 " + m.triangleCount + "  submesh " + m.subMeshes.length +
    "  通道 " + (meta.channels ? meta.channels.length : 0) + " / stream " + (meta.streams || 0));
  if (meta.channels) L.push("    通道 " + meta.channels.map((c) => c.index + ":" + c.role + "(" + c.formatName + "x" + c.dimension + ",s" + c.stream + ")").join(" "));
  if (meta.layout) {
    const lay = meta.layout;
    const ss = Object.keys(lay.strides).map(Number).sort((a, b) => a - b).map((s) => "s" + s + "@" + lay.base[s] + "×" + lay.strides[s]).join(" ");
    L.push("    布局 " + ss + " → " + lay.totalEnd + " / m_DataSize " + lay.dataSize +
      (lay.exact ? " (精确闭合)" : " (slack " + lay.slack + ")") +
      (lay.aligned.length ? "  对齐修正 " + JSON.stringify(lay.aligned) : ""));
  }
  L.push("    索引 " + (meta.indexSize === 4 ? "UInt32" : "UInt16") + "  max=" + m.checks.indexRange.max + " " + LVL[m.checks.indexRange.level]);
  if (m.checks.weights.level !== "skip") {
    const w = m.checks.weights;
    L.push("    权重 Σw 最大偏差 " + w.maxDev.toFixed(6) + "  超标 " + w.bad + "/" + w.sampled + " " + LVL[w.level]);
  }
  if (m.checks.bounds.level !== "skip") {
    const b = m.checks.bounds;
    L.push("    包围盒 计算 [" + b.computed.center.map((x) => x.toFixed(2)) + "] e[" + b.computed.extent.map((x) => x.toFixed(2)) + "]  Δ " + b.worst.toFixed(4) + " " + LVL[b.level]);
  }
  if (m.blendShapes && m.blendShapes.length) {
    const tf = m.blendShapes.reduce((a, s) => a + s.frameCount, 0);
    L.push("    BlendShape " + m.blendShapes.length + " 个 / " + tf + " 帧: " + m.blendShapes.slice(0, 6).map((s) => s.name).join(", "));
  }
  if (m.bindPose) L.push("    BindPose " + meta.bindPoseCount + " 个矩阵");
  if (m.materials) for (const mm of m.materials) {
    L.push("    submesh[" + mm.subMesh + "] idx " + mm.indexStart + ".." + (mm.indexStart + mm.indexCount - 1) + " → " + (mm.material || "(无材质)"));
  }
  for (const w of meta.warnings || []) L.push("    ! " + w);
  const fails = m.checks.failed || [], warns = m.checks.warned || [];
  L.push("    自校验 " + (fails.length ? "FAIL " + fails.join(",") : "PASS") + (warns.length ? "  WARN " + warns.join(",") : ""));
  return L.join("\n");
}

function meshSummary(m) {
  if (m.error) return { pathID: m.pathID, name: m.name, error: m.error };
  return {
    pathID: m.pathID, name: m.name, vertexCount: m.vertexCount, triangleCount: m.triangleCount,
    subMeshes: m.subMeshes.length, materials: m.materials, channels: m.meta.channels,
    layout: m.meta.layout, indexSize: m.meta.indexSize, skinSource: m.meta.skinSource,
    blendShapes: m.blendShapes.map((s) => ({ name: s.name, frameCount: s.frameCount, vertexCount: s.vertexCount })),
    bindPoseCount: m.meta.bindPoseCount, checks: m.checks, warnings: m.meta.warnings,
  };
}

/* ── 22. CLI ───────────────────────────────────────────────────────────── */
function usage() {
  return [
    "用法:",
    "  node meshparse.js <bundle> [--key <u64>] [--list] [--shapes]",
    "  node meshparse.js <bundle> --obj out.obj [--mesh 0|名字] [--flip-v]",
    "  node meshparse.js <bundle> --obj-dir <dir> | --json r.json [--strict]",
  ].join("\n");
}

function parseArgs(argv) {
  const o = { file: null, key: null, obj: null, objDir: null, mesh: null, json: null,
    flipV: false, quiet: false, strict: false, shapes: false, help: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    switch (a) {
      case "--key": o.key = argv[++i]; break;
      case "--obj": o.obj = argv[++i]; break;
      case "--obj-dir": o.objDir = argv[++i]; break;
      case "--mesh": o.mesh = argv[++i]; break;
      case "--json": o.json = argv[++i]; break;
      case "--shapes": o.shapes = true; break;
      case "--no-check": break;
      case "--flip-v": o.flipV = true; break;
      case "--quiet": o.quiet = true; break;
      case "--strict": o.strict = true; break;
      case "-h": case "--help": o.help = true; break;
      default:
        if (a.indexOf("--") === 0) throw new Error("未知参数 " + a);
        if (!o.file) o.file = a; else throw new Error("多余参数 " + a);
    }
  }
  return o;
}

function main(argv) {
  const args = parseArgs(argv);
  if (args.help || !args.file) { console.log(usage()); return args.help ? 0 : 1; }
  const file = path.resolve(args.file);
  let buf = fs.readFileSync(file);
  if (buf.toString("latin1", 0, 7) !== "UnityFS") {
    if (!args.key) throw new Error('不是明文 UnityFS（前 7 字节 "' + buf.toString("latin1", 0, 7) + '"），加密包请加 --key <u64>');
    buf = decryptBundle(buf, args.key);
    if (buf.toString("latin1", 0, 7) !== "UnityFS") throw new Error("解密后仍不是 UnityFS，key 可能不对");
  }
  const { ufs, files, meshes } = readBundleMeshes(buf, {});
  const ok = meshes.filter((m) => !m.error), bad = meshes.filter((m) => m.error);
  if (!args.quiet) {
    console.log("bundle " + file);
    console.log("  " + (ufs.unityVer || "?") + " / " + buf.length + " B / CAB " + files.length + " / Mesh " + meshes.length);
  }
  let chosen = ok;
  if (args.mesh != null) {
    if (/^\d+$/.test(String(args.mesh))) { const i = +args.mesh; chosen = ok[i] ? [ok[i]] : []; }
    else chosen = ok.filter((m) => String(m.name).toLowerCase().indexOf(String(args.mesh).toLowerCase()) >= 0);
  }
  if (!args.quiet) {
    for (const m of chosen.concat(bad)) console.log(formatMeshReport(m));
    const tv = ok.reduce((a, m) => a + m.vertexCount, 0), tt = ok.reduce((a, m) => a + m.triangleCount, 0);
    console.log("\n合计: mesh " + ok.length + "  顶点 " + tv + "  三角 " + tt + (bad.length ? "  失败 " + bad.length : ""));
  }
  if (args.shapes) for (const m of chosen) {
    if (!m.blendShapes || !m.blendShapes.length) continue;
    console.log("\n" + m.name + " BlendShape:");
    for (const s of m.blendShapes) console.log("  " + s.name + "  frames=" + s.frameCount + "  verts=" + s.vertexCount + "  w=[" + s.frames.map((f) => f.weight).join(", ") + "]");
  }
  if (args.obj) {
    const m = chosen[0];
    if (!m) throw new Error("没有可导出的 mesh");
    fs.writeFileSync(path.resolve(args.obj), meshToOBJ([m], { flipV: args.flipV }));
    if (!args.quiet) console.log("\nOBJ → " + path.resolve(args.obj) + "  (" + m.vertexCount + " v / " + m.triangleCount + " tri)");
  }
  if (args.objDir) {
    const dir = path.resolve(args.objDir);
    fs.mkdirSync(dir, { recursive: true });
    for (const m of chosen) {
      const p = path.join(dir, safeName(m.name) + ".obj");
      fs.writeFileSync(p, meshToOBJ([m], { flipV: args.flipV }));
      if (!args.quiet) console.log("OBJ → " + p);
    }
  }
  if (args.json) {
    fs.writeFileSync(path.resolve(args.json), JSON.stringify({
      bundle: file, unityVersion: ufs.unityVer, bytes: buf.length, meshes: chosen.map(meshSummary),
    }, null, 1));
    if (!args.quiet) console.log("JSON → " + path.resolve(args.json));
  }
  if (args.strict) {
    const failed = ok.filter((m) => m.checks && m.checks.failed && m.checks.failed.length);
    if (failed.length) { console.error("自校验失败 " + failed.length + " 个"); return 2; }
  }
  return (bad.length && !ok.length) ? 1 : 0;
}

module.exports = {
  decryptBundle, parseUnityFS, extractNodes, parseTypeTreeBlob, parseSerializedFile, readObject,
  parseMesh, openBundle, readRenderers, readBundleMeshes,
  interleaveForGL, meshToOBJ, formatMeshReport, meshSummary,
};

if (require.main === module) {
  try { process.exitCode = main(process.argv.slice(2)); }
  catch (e) { console.error("错误: " + (e && e.message ? e.message : e)); process.exitCode = 1; }
}
