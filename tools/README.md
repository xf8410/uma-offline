# umq — 本地反汇编查询工具

不再依赖 CI，直接查 `/sdcard/umameta/out/asmout/asm/` 里的全量汇编。

## 为什么

GitHub Actions 的日志有长度上限，每次查东西都被截断。
现在有本地汇编（389 MB / 324,922 个方法），直接本地 grep，结果写文件，永不截断。

## 用法

```bash
cd /sdcard/umameta/tools

# 1. 按方法名/类型名查
node umq.js method FailureRate
node umq.js method SingleModeTrainingFailureRateService

# 2. 查立即数（十进制或 0x）
node umq.js const 100
node umq.js const 0x64

# 3. 查谁调用了某个地址
node umq.js call 0x9ef2fa0

# 4. 任意正则
node umq.js grep "cmp.*#0x64"

# 5. 控制输出量
node umq.js method FailureRate --limit 10
node umq.js const 100 --limit 20 --full
```

## 输出

- 终端只打印**命中列表**（每行一个方法）
- 完整反汇编写到 `/sdcard/umameta/out/umq_out.txt`
- 用 `cat` 或编辑器直接看，不限长度

## 常用筛选组合

```bash
# 找所有含 100 比较且和 SingleMode 相关的
node umq.js grep "SingleMode" --limit 50

# 找某个方法被谁调用
node umq.js call 0x9ef30c8

# 找硬编码 30（可能对应 30% 失败率阈值）
node umq.js const 30 --limit 30
```

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `ASM_DIR` | `/sdcard/umameta/out/asmout/asm` | 汇编目录 |
| `UMQ_OUT` | `/sdcard/umameta/out/umq_out.txt` | 输出文件 |

## 全量汇编的来源

```
仓库: xf8410/uma-offline
workflow: full_disasm.yml
脚本: android/ci/mlab_full.py
产物: artifact full-asm (119 MB) → 解压后 asm/*.txt (389 MB)
```

**重建方式**：
```
gh workflow run full_disasm.yml -f max_ins=300
# 下载 artifact → 解压 → asm/*.txt
```

## 已知限制

- 每个方法最多 300 条指令，4015 个（1.24%）超长方法被截断
- 类型名有部分显示为 `?`（dump.cs 层级解析的残留），不影响按方法名搜索
- 指令数中位数 18、平均 33.5，300 条上限对绝大多数方法足够
