#!/usr/bin/env node
/** UnityFS (AssetBundle) 解析器 —— 自研，无依赖
 * 用法: node unityfs.js <bundle>           列出内容
 *       node unityfs.js <bundle> --extract <outdir>  解出所有文件
 */
const fs = require("fs");
const B = require("buffer").Buffer;
const { lz4BlockDecode } = require("./lz4block.js");

const COMP = { 0: "none", 1: "lzma", 2: "lz4", 3: "lz4hc" };
const align = (n, a) => Math.ceil(n / a) * a;

function parseHeader(b) {
  let pos = 0;
  const cstr = () => { const s = pos; while (b[pos] !== 0) pos++; pos++; return b.subarray(s, pos - 1).toString(); };
  const sig = cstr();
  if (sig !== "UnityFS") throw new Error("not UnityFS: " + sig);
  const formatVersion = b.readUInt32BE(pos); pos += 4;
  const unityVersion = cstr();
  const unityRevision = cstr();
  const size = Number(b.readBigInt64BE(pos)); pos += 8;
  const cib = b.readUInt32BE(pos); pos += 4;
  const uib = b.readUInt32BE(pos); pos += 4;
  const flags = b.readUInt32BE(pos); pos += 4;
  return { formatVersion, unityVersion, unityRevision, size, cib, uib, flags, dataStart: pos };
}

function parseBundle(file) {
  const b = fs.readFileSync(file);
  const h = parseHeader(b);
  const compType = h.flags & 0x3F;
  const atEnd = (h.flags & 0x80) !== 0;
  const needPad = (h.flags & 0x200) !== 0;

  // 定位 blocksInfo
  let infoStart;
  if (atEnd) infoStart = b.length - h.cib;
  else infoStart = needPad ? align(h.dataStart, 16) : h.dataStart;

  const raw = b.subarray(infoStart, infoStart + h.cib);
  const info = compType === 0 ? raw : lz4BlockDecode(raw, 0, raw.length, h.uib);

  // blocksInfo 解压后可能还有 padding
  let p = 0;
  // 探测：找到第一个非零 4 字节作为 blockCount
  let blockCount;
  if (info.readUInt32BE(0) === 0 && info.readUInt32BE(16) !== 0) p = 16;
  blockCount = info.readUInt32BE(p); p += 4;

  const blocks = [];
  for (let i = 0; i < blockCount; i++) {
    const u = info.readUInt32BE(p); p += 4;
    const c = info.readUInt32BE(p); p += 4;
    const f = info.readUInt16BE(p); p += 2;
    blocks.push({ uncompressedSize: u, compressedSize: c, flags: f });
  }

  const nodeCount = info.readUInt32BE(p); p += 4;
  const nodes = [];
  for (let i = 0; i < nodeCount; i++) {
    const offset = Number(info.readBigInt64BE(p)); p += 8;
    const size = Number(info.readBigInt64BE(p)); p += 8;
    const nflags = info.readUInt32BE(p); p += 4;
    const s = p; while (info[p] !== 0) p++; const path = info.subarray(s, p).toString(); p++;
    nodes.push({ path, offset, size, flags: nflags });
  }

  // 读取并解压所有 block 拼成 data
  let dataPos = infoStart + h.cib;
  if (needPad) dataPos = align(dataPos, 16);
  const chunks = [];
  for (const blk of blocks) {
    const rawBlock = b.subarray(dataPos, dataPos + blk.compressedSize);
    dataPos += blk.compressedSize;
    // 块之间连续，不做对齐（对齐只作用于起始）
    const isRaw = (blk.flags & 0x3F) === 0;
    chunks.push(isRaw ? rawBlock : lz4BlockDecode(rawBlock, 0, rawBlock.length, blk.uncompressedSize));
  }
  const data = B.concat(chunks);

  return { ...h, compType, blocks, nodes, data };
}

const file = process.argv[2];
if (!file) { console.log("用法: node unityfs.js <bundle> [--extract <dir>]"); process.exit(1); }
const r = parseBundle(file);

console.log(`signature:     UnityFS v${r.formatVersion}`);
console.log(`unityVersion:  ${r.unityVersion} (${r.unityRevision})`);
console.log(`size:          ${r.size}`);
console.log(`compression:   ${COMP[r.compType] || r.compType}`);
console.log(`blocks:        ${r.blocks.length}  总解压 ${r.data.length} 字节`);
console.log(`nodes:         ${r.nodes.length}`);
for (const n of r.nodes) {
  console.log(`  ${n.path.padEnd(50)} offset=${String(n.offset).padStart(8)} size=${String(n.size).padStart(8)} flags=0x${n.flags.toString(16)}`);
}

const exIdx = process.argv.indexOf("--extract");
if (exIdx > 0) {
  const outDir = process.argv[exIdx + 1];
  fs.mkdirSync(outDir, { recursive: true });
  for (const n of r.nodes) {
    const buf = r.data.subarray(n.offset, n.offset + n.size);
    fs.writeFileSync(require("path").join(outDir, n.path), buf);
    console.log(`extracted: ${n.path} (${buf.length} B)`);
  }
}
