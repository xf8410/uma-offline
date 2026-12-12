#!/usr/bin/env node
/**
 * umq — Umamusume Query，本地反汇编查询
 *
 * 命令:
 *   node umq.js method <关键词> [--limit N] [--full]
 *   node umq.js const  <数值>   [--limit N]
 *   node umq.js call   <RVA>    [--limit N]
 *   node umq.js grep   <正则>   [--limit N]
 *
 * 选项:
 *   --limit N   最多输出 N 个命中（默认全部）
 *   --full      常量和调用查询时也输出完整方法体（默认只输出匹配行）
 *
 * 输出: /sdcard/umameta/out/umq_out.txt（环境变量 UMQ_OUT 可改）
 *
 * 设计要点：结果始终写文件，终端只打印摘要，不会因为日志长度被截断。
 */
const fs = require("fs");
const path = require("path");

const ASM_DIR = process.env.ASM_DIR || "/sdcard/umameta/out/asmout/asm";
const OUT = process.env.UMQ_OUT || "/sdcard/umameta/out/umq_out.txt";

const argv = process.argv.slice(2);
const positional = [];
let limit = 0, full = false;
for (let i = 0; i < argv.length; i++) {
  if (argv[i] === "--limit") { limit = parseInt(argv[++i], 10) || 0; }
  else if (argv[i] === "--full") { full = true; }
  else positional.push(argv[i]);
}
const [cmd, arg] = positional;

function files() {
  return fs.readdirSync(ASM_DIR).filter(f => f.endsWith(".txt")).sort().map(f => path.join(ASM_DIR, f));
}

function* blocks() {
  for (const fp of files()) {
    const lines = fs.readFileSync(fp, "utf8").split("\n");
    let cur = null;
    for (const ln of lines) {
      if (ln.startsWith("#### ")) {
        if (cur) yield cur;
        cur = { header: ln.slice(5).trim(), lines: [], file: path.basename(fp) };
      } else if (cur) cur.lines.push(ln);
    }
    if (cur) yield cur;
  }
}

function usage() {
  console.log(`用法:
  node umq.js method <关键词> [--limit N] [--full]
  node umq.js const  <数值>   [--limit N] [--full]
  node umq.js call   <RVA>    [--limit N] [--full]
  node umq.js grep   <正则>   [--limit N]`);
  process.exit(1);
}

if (!cmd || !arg) usage();

const hits = [];
let scanned = 0;

if (cmd === "method") {
  const needle = arg.toLowerCase();
  for (const b of blocks()) {
    scanned++;
    if (b.header.toLowerCase().includes(needle)) {
      hits.push({ header: `#### ${b.header}   [${b.file}]`, body: b.lines });
      if (limit && hits.length >= limit) break;
    }
  }
} else if (cmd === "grep") {
  const re = new RegExp(arg, "i");
  for (const b of blocks()) {
    scanned++;
    if (re.test(b.header) || b.lines.some(l => re.test(l))) {
      hits.push({ header: `#### ${b.header}   [${b.file}]`, body: b.lines });
      if (limit && hits.length >= limit) break;
    }
  }
} else if (cmd === "const" || cmd === "call") {
  let pat;
  if (cmd === "const") {
    const n = arg.startsWith("0x") ? parseInt(arg, 16) : parseInt(arg, 10);
    pat = new RegExp(`#(0x${n.toString(16)}|${n})\\b`, "i");
  } else {
    const rva = arg.startsWith("0x") ? parseInt(arg, 16) : parseInt(arg, 10);
    pat = new RegExp(`#0x${rva.toString(16)}\\b`, "i");
  }
  for (const b of blocks()) {
    scanned++;
    const matched = b.lines.filter(l => pat.test(l));
    if (matched.length) {
      hits.push({
        header: `#### ${b.header}   [${b.file}]`,
        body: full ? b.lines : matched,
      });
      if (limit && hits.length >= limit) break;
    }
  }
} else {
  usage();
}

const meta = `# umq ${cmd} "${arg}"` + (limit ? ` --limit ${limit}` : "") + (full ? " --full" : "") +
  `\n# 扫描 ${scanned} 个方法，命中 ${hits.length} 个` +
  (limit && hits.length >= limit ? `（已截断到 ${limit}）` : "") + `\n`;

console.log(meta.trim());
if (!hits.length) { console.log("(无命中)"); process.exit(0); }

console.log("\n命中列表:");
hits.forEach(h => console.log("  " + h.header));

const text = meta + "\n" + hits.map(h => h.header + "\n" + h.body.join("\n")).join("\n\n");
fs.mkdirSync(path.dirname(OUT), { recursive: true });
fs.writeFileSync(OUT, text, "utf8");
const size = fs.statSync(OUT).size;
console.log(`\n完整输出: ${OUT}  (${(size / 1024).toFixed(1)} KB, ${hits.length} 个方法)`);
