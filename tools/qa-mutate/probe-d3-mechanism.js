// 逐字复刻守卫的 bodyOf + norm，检查 D3 变体下两条判据各自命中情况
const fs = require('fs');
const P = 'src/main/java/com/ccr/web/topic/TopicService.java';
const src = fs.readFileSync(P, 'utf8');

function bodyOf(src, name) {
  const decl = 'boolean ' + name + '(';
  const a = src.indexOf(decl);
  if (a < 0) throw new Error('找不到声明 ' + decl);
  let i = src.indexOf('(', a),
    d = 0,
    cp = -1;
  for (let k = i; k < src.length; k++) {
    const c = src[k];
    if (c === '(') d++;
    else if (c === ')') {
      d--;
      if (d === 0) {
        cp = k;
        break;
      }
    }
  }
  const open = src.indexOf('{', cp);
  d = 0;
  for (let k = open; k < src.length; k++) {
    const c = src[k];
    if (c === '{') d++;
    else if (c === '}') {
      d--;
      if (d === 0) return src.substring(open, k + 1);
    }
  }
  throw new Error('花括号不配平');
}

// 对应 Java: s.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)//.*$", " ").replaceAll("\\s+", " ").toUpperCase()
function norm(s) {
  return s
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/\/\/.*$/gm, ' ')
    .replace(/\s+/g, ' ')
    .toUpperCase();
}

const body = norm(bodyOf(src, 'canEditProjectTags'));
console.log('=== 写侧方法体归一后 ===');
console.log(body);
console.log('');
console.log('判据1 NOT EXISTS 命中      :', body.includes('NOT EXISTS'));
console.log('判据2 QUERYFOROBJECT 命中  :', body.includes('QUERYFOROBJECT'));
console.log('判据2 JDBCTEMPLATE 命中    :', body.includes('JDBCTEMPLATE'));
console.log('判据2 "SELECT " 命中       :', body.includes('SELECT '));
console.log('判据2 " FROM " 命中        :', body.includes(' FROM '));
console.log('');
const j1 = body.includes('NOT EXISTS');
const j2 =
  body.includes('QUERYFOROBJECT') ||
  body.includes('JDBCTEMPLATE') ||
  body.includes('SELECT ') ||
  body.includes(' FROM ');
console.log('断言1（assertFalse NOT EXISTS）会红吗 :', j1 ? '会红' : '不会红（绿）');
console.log('断言2（assertFalse SQL 形状）会红吗   :', j2 ? '会红' : '不会红（绿）');
console.log('');
console.log(
  j1 ? '结论：D3 靠判据1（NOT EXISTS）红' : j2 ? '结论：D3 靠判据2（SQL 形状）红，判据1 未命中' : '结论：两条都不红 —— 守卫漏红',
);
