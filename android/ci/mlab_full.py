#!/usr/bin/env python3
"""全量反汇编：把 dump.cs 里所有方法都反汇编出来。

输出格式（每方法一段）：
  #### Type.Method  RVA=0x...
    0x...  insn

分批写盘，每 BATCH 个方法一个文件，最后打包。
用法: python3 mlab_full.py libil2cpp.so dump.cs outdir [batch]
"""
import struct, sys, re, os

try:
    import capstone
except ImportError:
    print("!! 需要 capstone: pip install capstone")
    sys.exit(1)

RE_RVA = re.compile(r"//\s*RVA:\s*(0x[0-9A-Fa-f]+)")
RE_TYPE = re.compile(r"^\s*public\s+(?:sealed\s+|abstract\s+|static\s+|partial\s+)*(class|struct|interface|enum)\s+([A-Za-z_][\w`]*)")
RE_SIG_START = re.compile(r"^\t(?:public|private|internal|protected|static|virtual|override|abstract|sealed|extern|unsafe|new|readonly|\s)+[\w<>\[\],\.\?`]+\s+([A-Za-z_][\w]*)\s*\(")


class Elf:
    def __init__(self, path):
        self.d = open(path, "rb").read()
        assert self.d[:4] == b"\x7fELF"
        e_phoff = struct.unpack_from("<Q", self.d, 0x20)[0]
        e_phentsize = struct.unpack_from("<H", self.d, 0x36)[0]
        e_phnum = struct.unpack_from("<H", self.d, 0x38)[0]
        self.segs = []
        for i in range(e_phnum):
            o = e_phoff + i * e_phentsize
            if struct.unpack_from("<I", self.d, o)[0] != 1:
                continue
            flags = struct.unpack_from("<I", self.d, o + 4)[0]
            p_off = struct.unpack_from("<Q", self.d, o + 8)[0]
            p_va = struct.unpack_from("<Q", self.d, o + 16)[0]
            p_fsz = struct.unpack_from("<Q", self.d, o + 32)[0]
            self.segs.append((p_va, p_off, p_fsz, flags))
        self.code = [s for s in self.segs if s[3] & 1]
        print(f"ELF: {len(self.segs)} PT_LOAD, {len(self.code)} executable")

    def read(self, rva, n):
        for va, off, fsz, fl in self.code:
            if va <= rva < va + fsz:
                o = off + (rva - va)
                return self.d[o:o + n]
        return None


def parse_methods(dump_path):
    """从 dump.cs 解析 (type, name, rva)。

    dump.cs 的格式是 **RVA 行在前、方法签名在后**：
        // RVA: 0x9ef2fa0 VA: 0x76e9838fa0
        public static Int32 GetTrainingFailureRateIgnoreCharaEffect(...) { }

    所以不能在遇到 RVA 时立刻绑定名字（那会绑到上一个方法），
    而要先把 RVA 挂起，等下一个签名行出现时再配对。
    """
    out = []
    cur_type = "?"
    pending_rva = None
    with open(dump_path, "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            # 1) RVA 行（以 // 开头，必须先判）
            m = RE_RVA.search(line)
            if m:
                pending_rva = int(m.group(1), 16)
                continue

            st = line.strip()
            if not st or st.startswith("//"):
                continue

            # 2) 类型声明
            mt = RE_TYPE.match(line)
            if mt:
                cur_type = mt.group(2)
                pending_rva = None
                continue

            # 3) 签名行 —— 若前面挂着 RVA，就在这里配对
            if "(" in st and ("{ }" in st or st.endswith("{")):
                head = st.split("(")[0]
                nm = head.strip().split()[-1] if head.strip() else "?"
                if pending_rva is not None:
                    out.append([cur_type, nm, pending_rva])
                    pending_rva = None
    return out


def main():
    so_path = sys.argv[1]
    dump_path = sys.argv[2]
    outdir = sys.argv[3] if len(sys.argv) > 3 else "asm"
    batch = int(sys.argv[4]) if len(sys.argv) > 4 else 20000
    max_ins = int(os.environ.get("MAX_INS", "50"))

    os.makedirs(outdir, exist_ok=True)
    elf = Elf(so_path)
    methods = parse_methods(dump_path)
    print(f"方法总数: {len(methods)}  每批 {batch}  每方法最多 {max_ins} 条")

    md = capstone.Cs(capstone.CS_ARCH_ARM64, capstone.CS_MODE_ARM)
    md.detail = False

    seen = set()
    uniq = []
    for t, n, r in methods:
        if r in seen:
            continue
        seen.add(r)
        uniq.append((t, n, r))
    print(f"去重后 RVA 数: {len(uniq)}")

    fno = 0
    fh = None
    cnt = 0
    total = 0
    for i, (t, n, rva) in enumerate(uniq):
        if total % batch == 0:
            if fh:
                fh.close()
            fno += 1
            fh = open(os.path.join(outdir, f"asm_{fno:03d}.txt"), "w", encoding="utf-8")
        code = elf.read(rva, max_ins * 4 + 16)
        fh.write(f"#### {t}.{n}  RVA=0x{rva:x}\n")
        if code:
            for ins in md.disasm(code, rva):
                fh.write(f"  {ins.address:#010x}  {ins.mnemonic:<8}{ins.op_str}\n")
                cnt += 1
                # 遇到 ret / br / b（无条件跳转）视为方法结束，停止越界
                if ins.mnemonic in ("ret", "br", "b"):
                    break
                if cnt >= max_ins:
                    break
        cnt = 0
        total += 1
        if total % 20000 == 0:
            print(f"  进度 {total}/{len(uniq)}")
    if fh:
        fh.close()
    print(f"完成: {fno} 个文件")


if __name__ == "__main__":
    main()
