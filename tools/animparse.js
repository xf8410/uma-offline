#!/usr/bin/env node
/**
 * AnimationClip 解析器（classId=74）
 * 
 * 关键结论（字节级验证）：
 *  - Keyframe 有三种尺寸，必须读 node.byteSize：
 *      QuaternionCurve 88B = time(f32) + value(f4) + inSlope(f4) + outSlope(f4) + weightedMode(i32) + inWeight(f4) + outWeight(f4)
 *      Vector3Curve    68B = time(f32) + value(f3) + inSlope(f3) + outSlope(f3) + weightedMode(i32)
 *      FloatCurve      28B = time(f32) + value(f32) + inSlope(f32) + outSlope(f32) + weightedMode(i32)
 *  - 这批动画 m_Compressed=0，未压缩
 *  - 骨骼路径明文在 curve.path（"父/子" 形式）
 *  - 数组判定看 typeStr == 0x80000031 (Array common string)
 *  - metaFlag & 0x4000 = 对齐
 */
const fs = require("fs");
const path = require("path");
const { lz4BlockDecode } = require("./lz4block.js");

const align = (n, a) => Math.ceil(n / a) * a;
const align4 = (p) => (p + 3) & ~3;

const COMMON = (() => {
  for (const p of ["/sdcard/umameta/tools/uma-asset/common_strings.json", "/sdcard/umameta/tools/common_strings.json"]) {
    try { return JSON.parse(fs.readFileSync(p, "utf8")); } catch (e) {}
  }
  return {};
})();

function loadSF(file) {
  const b = fs.readFileSync(file);
  let p = 0;
  const cstr = () => { const s = p; while (p < b.length && b[p] !== 0) p++; p++; return b.subarray(s, p - 1).toString(); };
  if (cstr() !== "UnityFS") return { sf: b, nodes: [] };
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

function parseSF(buf) {
  const version = buf.readUInt32BE(8);
  let p = 48; while (p < buf.length && buf[p] !== 0) p++; p++;
  const platform = buf.readUInt32LE(p); p += 4;
  const typeTreeEnabled = buf[p++] !== 0;
  const typeCount = buf.readUInt32LE(p); p += 4;
  const types = [];
  for (let t = 0; t < typeCount; t++) {
    const classId = buf.readUInt32LE(p); p += 4;
    p += 1;
    const si = buf.readInt16LE(p); p += 2;
    p += (si >= 0) ? 32 : 16;
    const nc = buf.readUInt32LE(p); p += 4;
    const ss = buf.readUInt32LE(p); p += 4;
    const nodes = [];
    for (let n = 0; n < nc; n++, p += 32) {
      if (p + 32 > buf.length) return null;
      nodes.push({
        level: buf[p+2], flags: buf[p+3],
        type: buf.readUInt32LE(p+4), name: buf.readUInt32LE(p+8),
        byteSize: buf.readInt32LE(p+12), idx: buf.readUInt32LE(p+16),
        meta: buf.readUInt32LE(p+20)
      });
    }
    const strBuf = buf.subarray(p, p + ss); p += ss + 4;
    const getStr = (off) => {
      const v = off >>> 0;
      if (v & 0x80000000) {
        const i = v & 0x7FFFFFFF;
        return COMMON[i] || `<c${i}>`;
      }
      if (v >= strBuf.length) return "?";
      let e = v; while (e < strBuf.length && strBuf[e] !== 0) e++;
      return strBuf.subarray(v, e).toString();
    };
    types.push({ classId, nodes, getStr });
  }
  return { version, platform, typeTreeEnabled, typeCount, types, treeEnd: p };
}

function parseObjectTable(buf, treeEnd, typeCount) {
  const headerDataOffset = buf.readUInt32BE(36);
  const sfSize = buf.length;
  const starts = [treeEnd];
  for (let d = 4; d <= 256; d += 4) starts.push(treeEnd + d);
  for (const s of starts) {
    if (s + 4 > sfSize) continue;
    const count = buf.readUInt32LE(s);
    if (count <= 0 || count > 200000) continue;
    const recs = [];
    let p = s + 4;
    let ok = true;
    for (let i = 0; i < count; i++) {
      p = align4(p);
      if (p + 24 > sfSize) { ok = false; break; }
      const pathID = Number(buf.readBigInt64LE(p));
      const byteStart = Number(buf.readBigInt64LE(p + 8));
      const byteSize = buf.readUInt32LE(p + 16);
      const typeID = buf.readUInt32LE(p + 20);
      if (byteStart < 0 || byteSize < 0 || byteSize > sfSize || typeID >= typeCount) { ok = false; break; }
      recs.push({ pathID, byteStart, byteSize, typeID });
      p += 24;
    }
    if (!ok || !recs.length) continue;
    const tableEnd = align4(p);
    let maxEnd = 0;
    for (const r of recs) maxEnd = Math.max(maxEnd, r.byteStart + r.byteSize);
    const tries = [];
    if (maxEnd > 0 && maxEnd <= sfSize) tries.push(sfSize - maxEnd);
    if (headerDataOffset > 0) tries.push(headerDataOffset);
    for (const base of tries) {
      if (base < tableEnd || base > sfSize) continue;
      let good = true;
      for (const r of recs) { if (base + r.byteStart + r.byteSize > sfSize) { good = false; break; } }
      if (!good) continue;
      for (const r of recs) r.off = base + r.byteStart;
      return { count, recs, dataOffset: base };
    }
  }
  return null;
}

/** 类型树驱动的读取器 */
class R {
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
  str() { const n = this.i32(); const s = this.b.toString("utf8", this.p, this.p + n); this.p += n; this.a(4); return s; }
}

const PRIM = {
  "SInt8": r => r.i8(), "UInt8": r => r.u8(), "bool": r => r.u8() !== 0, "char": r => r.u8(),
  "short": r => r.i16(), "SInt16": r => r.i16(), "unsigned short": r => r.u16(), "UInt16": r => r.u16(),
  "int": r => r.i32(), "SInt32": r => r.i32(), "unsigned int": r => r.u32(), "UInt32": r => r.u32(),
  "long long": r => r.i64(), "SInt64": r => r.i64(), "unsigned long long": r => r.i64(), "UInt64": r => r.i64(),
  "float": r => r.f32(), "double": () => 0
};

function buildTree(flatNodes, getStr) {
  const root = { level: -1, children: [], name: "Base", type: "Base", meta: 0, byteSize: -1 };
  const stack = [root];
  for (const n of flatNodes) {
    while (stack.length > 1 && stack[stack.length - 1].level >= n.level) stack.pop();
    const node = {
      level: n.level, type: getStr(n.type), name: getStr(n.name),
      byteSize: n.byteSize, meta: n.meta, idx: n.idx, children: []
    };
    stack[stack.length - 1].children.push(node);
    stack.push(node);
  }
  return root;
}

/**
 * 读完一个字段，返回 p 前进后的位置
 * 对 Keyframe 数组，用 node.byteSize 决定每个元素的尺寸
 */
function readField(buf, p, node) {
  const t = node.type;
  const kids = node.children || [];

  if (t === "string") {
    const n = buf.readInt32LE(p); p += 4;
    const s = buf.toString("utf8", p, p + n); p += n; p = align4(p);
    return { value: s, p };
  }
  if (PRIM[t]) {
    const v = PRIM[t]({ i8:()=>{const x=buf.readInt8(p);p+=1;return x;}, u8:()=>{const x=buf.readUInt8(p);p+=1;return x;},
      i16:()=>{const x=buf.readInt16LE(p);p+=2;return x;}, u16:()=>{const x=buf.readUInt16LE(p);p+=2;return x;},
      i32:()=>{const x=buf.readInt32LE(p);p+=4;return x;}, u32:()=>{const x=buf.readUInt32LE(p);p+=4;return x;},
      i64:()=>{const x=Number(buf.readBigInt64LE(p));p+=8;return x;}, f32:()=>{const x=buf.readFloatLE(p);p+=4;return x;} });
    if (node.meta & 0x4000) p = align4(p);
    return { value: v, p };
  }
  if (t === "TypedData" || t === "TypelessData") {
    const n = buf.readInt32LE(p); p += 4;
    p += n; p = align4(p);
    return { value: { bytes: n }, p };
  }
  // 数组：kids[0]=size(int), kids[1]=元素
  const isArray = (t === "Array" || t === "vector") ||
                  (kids.length === 2 && kids[0].type === "int" && (kids[0].name === "size" || kids[0].name === "Array"));
  if (isArray && kids.length >= 2) {
    const sz = buf.readInt32LE(p); p += 4;
    const elem = kids[kids.length - 1];
    const arr = [];
    const elemFixed = elem.byteSize > 0 && elem.children.length === 0;
    for (let i = 0; i < sz; i++) {
      if (elemFixed) {
        // 定长元素（如 Keyframe）：直接按 byteSize 跳过，只记录偏移
        arr.push({ off: p, size: elem.byteSize });
        p += elem.byteSize;
      } else {
        const r = readField(buf, p, elem);
        arr.push(r.value);
        p = r.p;
      }
    }
    if (node.meta & 0x4000) p = align4(p);
    return { value: arr, p };
  }
  if ((t === "vector" || t === "Array") && kids.length === 1) {
    const r = readField(buf, p, kids[0]);
    return r;
  }
  // 结构体
  const obj = {};
  for (const c of kids) {
    const r = readField(buf, p, c);
    obj[c.name] = r.value;
    p = r.p;
  }
  if (node.meta & 0x4000) p = align4(p);
  return { value: obj, p };
}

/** 读 Keyframe 数组的原始数据 */
function readKeyframes(buf, offsets, size) {
  return offsets.map(({ off, size: sz }) => {
    const kf = { time: buf.readFloatLE(off), value: buf.readFloatLE(off + 4) };
    if (sz === 88) {
      kf.value = [buf.readFloatLE(off+4), buf.readFloatLE(off+8), buf.readFloatLE(off+12), buf.readFloatLE(off+16)];
      kf.inSlope = [buf.readFloatLE(off+20), buf.readFloatLE(off+24), buf.readFloatLE(off+28), buf.readFloatLE(off+32)];
      kf.outSlope = [buf.readFloatLE(off+36), buf.readFloatLE(off+40), buf.readFloatLE(off+44), buf.readFloatLE(off+48)];
      kf.weightedMode = buf.readInt32LE(off+52);
    } else if (sz === 68) {
      kf.value = [buf.readFloatLE(off+4), buf.readFloatLE(off+8), buf.readFloatLE(off+12)];
      kf.inSlope = [buf.readFloatLE(off+16), buf.readFloatLE(off+20), buf.readFloatLE(off+24)];
      kf.outSlope = [buf.readFloatLE(off+28), buf.readFloatLE(off+32), buf.readFloatLE(off+36)];
      kf.weightedMode = buf.readInt32LE(off+40);
    } else if (sz === 28) {
      kf.inSlope = buf.readFloatLE(off+8);
      kf.outSlope = buf.readFloatLE(off+12);
      kf.weightedMode = buf.readInt32LE(off+16);
    }
    return kf;
  });
}

const file = process.argv[2];
const mode = process.argv[3] || "";
if (!file) { console.log("用法: node animparse.js <bundle> [--curves|--summary]"); process.exit(1); }

const { sf, nodes } = loadSF(file);
const parsed = parseSF(sf);
if (!parsed) { console.log("类型树解析失败"); process.exit(1); }
const tbl = parseObjectTable(sf, parsed.treeEnd, parsed.typeCount);
if (!tbl) { console.log("对象表解析失败"); process.exit(1); }

const animTypeIdx = parsed.types.findIndex(t => t.classId === 74);
if (animTypeIdx < 0) { console.log("本 bundle 没有 AnimationClip"); process.exit(0); }

const animObjs = tbl.recs.filter(o => o.typeID === animTypeIdx);
console.log(`AnimationClip: ${animObjs.length} 个`);
console.log(`types=${parsed.typeCount}  treeEnd=${parsed.treeEnd}  dataOffset=${tbl.dataOffset}`);

for (const o of animObjs) {
  const type = parsed.types[o.typeID];
  const tree = buildTree(type.nodes, type.getStr);
  const r = readField(sf, o.off, tree.children[0] || tree);
  const v = r.value;
  
  const name = v.m_Name || "(无名)";
  const sampleRate = v.m_SampleRate || 0;
  const rotCurves = v.m_RotationCurves || [];
  const posCurves = v.m_PositionCurves || [];
  const scaleCurves = v.m_ScaleCurves || [];
  const floatCurves = v.m_FloatCurves || [];
  
  // 提取骨骼路径
  const paths = new Set();
  const extractPath = (curves) => {
    for (const c of curves) {
      const p = c && (c.path || (c.m_Path));
      if (p) paths.add(p);
    }
  };
  extractPath(rotCurves); extractPath(posCurves); extractPath(scaleCurves); extractPath(floatCurves);
  
  // 总关键帧数
  let totalKeys = 0;
  const countKeys = (curves) => {
    for (const c of curves) {
      const cv = c && c.curve;
      if (cv && Array.isArray(cv.m_Curve)) totalKeys += cv.m_Curve.length;
    }
  };
  countKeys(rotCurves); countKeys(posCurves); countKeys(scaleCurves); countKeys(floatCurves);
  
  console.log(`\n=== ${name} ===`);
  const mc = v.m_MuscleClip || {};
  const t0 = mc.m_StartTime, t1 = mc.m_StopTime;
  console.log(`  采样率: ${sampleRate}  时长: ${(t1||0).toFixed(3)}s (${t0||0} ~ ${t1||0})`);
  console.log(`  曲线: 旋转${rotCurves.length} 位置${posCurves.length} 缩放${scaleCurves.length} 浮点${floatCurves.length}`);
  console.log(`  骨骼路径: ${paths.size} 个`);
  console.log(`  总关键帧: ${totalKeys}`);
  if (paths.size && mode === "--curves") {
    console.log(`  前 10 条路径:`);
    [...paths].slice(0, 10).forEach(p => console.log(`    ${p}`));
  }
  if (mode === "--curves" && floatCurves.length) {
    const fc = floatCurves[0];
    const curve = fc && fc.curve && fc.curve.m_Curve;
    if (Array.isArray(curve) && curve.length) {
      console.log(`  第一条浮点曲线: attribute=${fc.attribute} path=${fc.path} 帧数=${curve.length}`);
      const kfs = readKeyframes(sf, curve, 0);
      kfs.slice(0, 5).forEach(k => console.log(`    t=${k.time.toFixed(3)} v=${typeof k.value === 'number' ? k.value.toFixed(4) : JSON.stringify(k.value)}`));
    }
  }
}
