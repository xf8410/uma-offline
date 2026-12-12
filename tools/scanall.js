#!/usr/bin/env node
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
  for (let i = 0; i < blockCount; i++) q += 10;
  const nodeCount = info.readUInt32BE(q); q += 4;
  const nodes = [];
  for (let i = 0; i < nodeCount; i++) {
    const offset = Number(info.readBigInt64BE(q)); q += 8;
    const nsize = Number(info.readBigInt64BE(q)); q += 8;
    const nf = info.readUInt32BE(q); q += 4;
    const s = q; while (q < info.length && info[q] !== 0) q++;
    const pp = info.subarray(s, q).toString(); q++;
    nodes.push({ path: pp, offset, size: nsize });
  }
  return { ver, uv, rev, size, nodes, blockCount };
}

const dir = process.argv[2], outFile = process.argv[3];
const files = fs.readdirSync(dir).filter(f => fs.statSync(path.join(dir, f)).isFile());
const lines = ["file\tver\trev\tsize\tblocks\tnodes\tpaths"];
let ok = 0, bad = 0;
for (const f of files) {
  try {
    const r = readBundle(path.join(dir, f));
    if (!r) { bad++; continue; }
    lines.push(`${f}\t${r.ver}\t${r.rev}\t${r.size}\t${r.blockCount}\t${r.nodes.length}\t${r.nodes.map(n=>n.path).join(";")}`);
    ok++;
  } catch (e) { bad++; }
}
fs.writeFileSync(outFile, lines.join("\n"));
console.log(`扫描 ${files.length}：成功 ${ok}  失败 ${bad}`);
