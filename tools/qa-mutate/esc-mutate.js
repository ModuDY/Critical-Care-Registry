const fs = require('fs');
const P = 'src/main/java/com/ccr/web/DatasetBuilderService.java';
let s = fs.readFileSync(P, 'utf8');
const before = s;

// 用正则而非字面量匹配：本文件是 CRLF，且 Java 源码里反斜杠层数多，
// 字面量拼串极易对不上 —— 上一版就因为这个「变异未生效」而白跑了一次。
// 教训：变异没注入成功时跑出来的绿，是原始态的绿，不能当证据。
const re = /case '\\t' -> sb\.append\("\\\\t"\);[\s\S]*?default -> \{\s*if \(c < 0x20\) \{\s*sb\.append\(String\.format\("\\\\u%04x", \(int\) c\)\);\s*\} else \{\s*sb\.append\(c\);\s*\}\s*\}/;

if (!re.test(s)) {
  console.log('!! 正则未命中，变异作废');
  const i = s.indexOf('private static String esc');
  console.log(JSON.stringify(s.substring(i, i + 800)));
  process.exit(2);
}
s = s.replace(re, 'default -> sb.append(c);');
if (s === before) {
  console.log('!! 替换未生效');
  process.exit(2);
}
fs.writeFileSync(P, s, 'utf8');
console.log('变异已注入：esc 退回只转四类（去掉 \\t \\b \\f 与 <0x20 兜底）');
