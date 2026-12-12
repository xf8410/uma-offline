#!/usr/bin/env node
/** Unity SerializedFile v22 完整解析器（自研，零依赖）
 * 用法: node sf.js <CAB文件> [--dump-node <classId>]
 */
const fs = require("fs");
const b = fs.readFileSync(process.argv[2]);

const NAMES = {1:"GameObject",4:"Transform",21:"Material",28:"Texture2D",43:"Mesh",
  48:"Shader",114:"MonoBehaviour",115:"MonoScript",128:"Font",142:"AssetBundle",213:"Sprite",
  222:"CanvasRenderer",223:"Canvas",224:"RectTransform",83:"AudioClip",74:"AnimationClip"};

function parse() {
  const version = b.readUInt32BE(8);
  let p = 48; while (b[p] !== 0) p++;
  const unityVersion = b.subarray(48, p).toString(); p++;
  const targetPlatform = b.readUInt32LE(p); p += 4;
  const typeTreeEnabled = b[p++];
  const typeCount = b.readUInt32LE(p); p += 4;

  const types = [];
  for (let t = 0; t < typeCount; t++) {
    const classId = b.readUInt32LE(p); p += 4;
    const isStripped = b[p++];
    const scriptIdx = b.readInt16LE(p); p += 2;
    p += (scriptIdx >= 0) ? 32 : 16;
    const nodeCount = b.readUInt32LE(p); p += 4;
    const strSize = b.readUInt32LE(p); p += 4;
    const nodes = [];
    for (let n = 0; n < nodeCount; n++, p += 32) {
      nodes.push({ ver: b.readUInt16LE(p), lv: b[p+2], tfl: b[p+3],
        type: b.readUInt32LE(p+4), name: b.readUInt32LE(p+8),
        size: b.readUInt32LE(p+12), idx: b.readUInt32LE(p+16), meta: b.readUInt32LE(p+20) });
    }
    const strBuf = b.subarray(p, p + strSize); p += strSize + 4;
    const getStr = (off) => {
      const v = off >>> 0;
      if (v & 0x80000000) {
        const o = v & 0x7FFFFFFF;
        if (o >= strBuf.length) return `<oob>`;
        let e = o; while (e < strBuf.length && strBuf[e] !== 0) e++;
        return strBuf.subarray(o, e).toString();
      }
      return `<builtin:${v}>`;
    };
    types.push({ classId, scriptIdx, nodes, getStr });
  }

  // 对象表
  const objectCount = b.readUInt32LE(p); p += 4;
  const objects = [];
  for (let i = 0; i < objectCount; i++) {
    const pathId = Number(b.readBigInt64LE(p));
    const byteStart = Number(b.readBigInt64LE(p + 8));
    const byteSize = b.readUInt32LE(p + 16);
    const typeID = b.readUInt32LE(p + 20);
    p += 24;
    objects.push({ pathId, byteStart, byteSize, typeID });
  }
  return { version, unityVersion, targetPlatform, typeCount, types, objects, objTableEnd: p };
}

const r = parse();
console.log(`SerializedFile v${r.version}  ${r.unityVersion}  platform=${r.targetPlatform}`);
console.log(`类型 ${r.typeCount} 个   对象 ${r.objects.length} 个`);
console.log("");
console.log("=== 类型定义 ===");
r.types.forEach((t, i) => {
  console.log(`[${i}] classId=${String(t.classId).padStart(3)} ${(NAMES[t.classId]||"?").padEnd(14)} nodes=${t.nodes.length} scriptIdx=${t.scriptIdx}`);
});
console.log("");
console.log("=== 对象列表 ===");
for (const o of r.objects) {
  const t = r.types[o.typeID];
  const nm = t ? (NAMES[t.classId] || "class" + t.classId) : "?";
  console.log(`  pathId=${String(o.pathId).padStart(20)} type=${String(o.typeID).padStart(2)} ${nm.padEnd(14)} dataOffset=${String(o.byteStart).padStart(6)} size=${String(o.byteSize).padStart(6)}`);
}
console.log(`\n对象表结束: ${r.objTableEnd}`);
