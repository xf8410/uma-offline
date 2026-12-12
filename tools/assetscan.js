#!/usr/bin/env node
/** 全量资源扫描：从 bundle 提取所有字符串并按类型分类 */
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
  const ver = b.readUInt32BE(p); p += 4;
  const uv = cstr(); const rev = cstr();
  const size = Number(b.readBigInt64BE(p)); p += 8;
  const cib = b.readUInt32BE(p); p += 4;
  const uib = b.readUInt32BE(p); p += 4;
  const flags = b.readUInt32BE(p); p += 4;
  const compType = flags & 0x3F, atEnd = (flags & 0x80) !== 0, pad = (flags & 0x200) !== 0;
  let infoStart = atEnd ? b.length - cib : (pad ? align(p, 16) : p);
  const raw = b.subarray(infoStart, infoStart + cib);
  let info = compType === 0 ? raw : lz4BlockDecode(raw, 0, raw.length, uib);
  let q = (info.readUInt32BE(0) === 0 && info.readUInt32BE(16) !== 0) ? 16 : 0;
  const blockCount = info.readUInt32BE(q); q += 4;
  const blocks = [];
  for (let i = 0; i < blockCount; i++) { blocks.push({ u: info.readUInt32BE(q), c: info.readUInt32BE(q+4), f: info.readUInt16BE(q+8) }); q += 10; }
  const nodeCount = info.readUInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nodeCount; i++) {
    const offset = Number(info.readBigInt64BE(q)); q += 8;
    const nsize = Number(info.readBigInt64BE(q)); q += 8;
    const nf = info.readUInt32BE(q); q += 4;
    const s = q; while (q < info.length && info[q] !== 0) q++;
    nodes.push({ path: info.subarray(s, q).toString(), offset, size: nsize, flags: nf }); q++;
  }
  let dp = infoStart + cib; if (pad) dp = align(dp, 16);
  const chunks = [];
  for (const blk of blocks) {
    const rb = b.subarray(dp, dp + blk.c); dp += blk.c;
    chunks.push((blk.f & 0x3F) === 0 ? rb : lz4BlockDecode(rb, 0, rb.length, blk.u));
  }
  return { ver, uv, rev, size, nodes, data: B.concat(chunks) };
}

function scanStrings(buf) {
  const out = new Set();
  for (let i = 0; i < buf.length - 8; i++) {
    const len = buf.readUInt32LE(i);
    if (len < 3 || len > 300) continue;
    if (i + 4 + len > buf.length) continue;
    let ok = true;
    for (let k = 0; k < len; k++) { const c = buf[i + 4 + k]; if (c < 0x20 || c > 0x7e) { ok = false; break; } }
    if (!ok) continue;
    out.add(buf.subarray(i + 4, i + 4 + len).toString());
  }
  return [...out];
}

const dir = process.argv[2], outFile = process.argv[3];
const files = fs.readdirSync(dir).filter(f => fs.statSync(path.join(dir, f)).isFile());
const allNames = new Set();
let ok = 0, fail = 0;
const perFile = [];
for (const f of files) {
  try {
    const r = readBundle(path.join(dir, f));
    if (!r) { fail++; continue; }
    const sfNode = r.nodes.find(n => !n.path.endsWith(".resS"));
    if (!sfNode) { fail++; continue; }
    const sf = r.data.subarray(sfNode.offset, sfNode.offset + sfNode.size);
    const names = scanStrings(sf);
    names.forEach(n => allNames.add(n));
    perFile.push(`${f}\t${names.length}\t${names.slice(0,5).join("|")}`);
    ok++;
  } catch (e) { fail++; }
}
const isAsset = (x) => {
  if (x.startsWith("archive:")) return true;
  if (x.includes("/")) return true;
  if (/\.(png|jpg|dds|asset|prefab|mat|anim|controller|wav|mp3|acb|awb|bytes|json|txt|shader)$/i.test(x)) return true;
  if (/^(tex_|tx_|as_|an_|dum_|se_|bgm_|vs_|ch_|sm_|so_|bg_|ef_|mo_)/.test(x)) return true;
  if (x.length > 25) return true;
  return false;
};
const arr = [...allNames].filter(isAsset).sort();
fs.writeFileSync(outFile, arr.join("\n"));
console.log(`扫描 ${files.length}：成功 ${ok} 失败 ${fail}`);
console.log(`唯一字符串: ${arr.length}`);
console.log(`输出: ${outFile}`);
