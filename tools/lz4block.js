#!/usr/bin/env node
/** LZ4 block（无 frame 头）解码器 —— Unity 用这种 */
function lz4BlockDecode(src, srcStart, srcEnd, dstSize) {
  const dst = Buffer.alloc(dstSize);
  let i = srcStart, d = 0;
  while (i < srcEnd) {
    const token = src[i++];
    let litLen = token >> 4;
    if (litLen === 15) { let b; do { b = src[i++]; litLen += b; } while (b === 255); }
    for (let k = 0; k < litLen; k++) dst[d++] = src[i++];
    if (i >= srcEnd) break;
    const offset = src[i] | (src[i + 1] << 8); i += 2;
    let matchLen = token & 0x0f;
    if (matchLen === 15) { let b; do { b = src[i++]; matchLen += b; } while (b === 255); }
    matchLen += 4;
    let ref = d - offset;
    for (let k = 0; k < matchLen; k++) dst[d++] = dst[ref++];
  }
  return dst.subarray(0, d);
}
module.exports = { lz4BlockDecode };
