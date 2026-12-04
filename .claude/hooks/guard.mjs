// PreToolUse hook (Bash|PowerShell): chặn lệnh phá git flow hoặc khó hoàn tác (ADR-0002).
// Exit 2 = chặn, stderr được trả cho Claude. Tự kiểm: node .claude/hooks/guard.mjs --self-test
// Đây là lớp nhắc nhở, không phải hàng rào: lệnh viết vòng (biến, alias, script) vẫn lọt. Hàng rào thật là branch protection trên GitHub.
import { execFileSync, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const SEG = String.raw`[^;&|\n]*`; // trong cùng một lệnh con
const PUSH = String.raw`\bgit\b${SEG}\bpush\b`;
const RULES = [
  [new RegExp(String.raw`${PUSH}${SEG}(\s--force|\s-[a-zA-Z]*f|\s\+\S|\s--mirror\b|\s--prune\b)`), 'Cấm force push, --mirror, --prune.'],
  [new RegExp(String.raw`${PUSH}${SEG}\s\S*:(refs/heads/)?(main|master)\b`), 'Cấm ghi đè main trên remote; vào main chỉ bằng merge --no-ff rồi push main.'],
  [new RegExp(String.raw`${PUSH}(?=${SEG}\s(-d|--delete)\b)(?=${SEG}\s(refs/heads/)?(main|master)(\s|$))`), 'Cấm xoá main trên remote.'],
  [new RegExp(String.raw`\bgit\b${SEG}\breset\b${SEG}--hard\b`), 'Cấm git reset --hard.'],
  [new RegExp(String.raw`\bgit\b${SEG}\bclean\b${SEG}\s-\w*f`), 'Cấm git clean -f.'],
  [new RegExp(String.raw`--no-verify\b`), 'Cấm bỏ qua hook (--no-verify).'],
  [new RegExp(String.raw`\bgit\b${SEG}\bcommit\b${SEG}\s-[a-zA-Z]*n`), 'Cấm bỏ qua hook (commit -n).'],
  [/core\.hooksPath/i, 'Cấm đổi core.hooksPath.'],
  [new RegExp(String.raw`\bgit\b${SEG}(\bconfig\b${SEG}|\s-c\s*)\b(remote|url)\.`), 'Cấm đổi cấu hình remote.'],
  [new RegExp(String.raw`\bgit\b${SEG}\bbranch\b${SEG}\s-[dDmM]\w*\s+(main|master)\b`), 'Cấm xoá hoặc đổi tên main.'],
  [new RegExp(String.raw`\bgit\b${SEG}\bremote\b${SEG}\b(add|remove|rm|rename|set-url)\b`), 'Cấm đổi remote.'],
  [new RegExp(String.raw`\brm\s+-\w*r\w*\s+(/|~|\.\.|\$HOME|[A-Za-z]:[\\/]?)(\s|$)`), 'Cấm rm -r ở thư mục gốc, home hoặc thư mục cha.'],
];

// Thay nội dung message (-m/--message của commit/merge/tag) bằng MSG, rồi bỏ mọi dấu nháy còn lại
// để refspec như "+main" vẫn bị soát như +main.
const MSG_RE = new RegExp(String.raw`(\b(?:commit|merge|tag)\b[^;&|\n]*?\s(?:-[a-zA-Z]*m|--message)(?:=|\s*))("(?:[^"\\]|\\.)*"|'[^']*')`);
export function normalize(command) {
  let s = command, n;
  while ((n = s.replace(MSG_RE, '$1MSG')) !== s) s = n;
  return s.replace(/["']/g, '');
}

export function check(command, branchOf) {
  const cmd = normalize(command);
  for (const [re, msg] of RULES) if (re.test(cmd)) return msg;
  // ponytail: lấy nhánh ở cwd của tool; lệnh "cd khác && git commit" hoặc "git -C" không được soát.
  if (new RegExp(String.raw`\bgit\b${SEG}\bcommit\b`).test(cmd)) {
    const b = branchOf();
    if (!b) return 'Không xác định được nhánh hiện tại; không commit.';
    if (b === 'main') return 'Cấm commit trực tiếp trên main; mở nhánh <loại>/<ID>-<slug> (git-manager start).';
  }
  return null;
}

function currentBranch(cwd) {
  try { return execFileSync('git', ['rev-parse', '--abbrev-ref', 'HEAD'], { cwd, encoding: 'utf8' }).trim(); }
  catch { return null; }
}

if (process.argv[2] === '--self-test') {
  const bad = ['git push --force origin x', 'git push -f', 'git push origin +feat/a', 'git push origin feat/a:main',
    'git push origin --delete main', 'git reset --hard HEAD~1', 'git clean -fd', 'git commit --no-verify -m x',
    'git branch -D main', 'git remote set-url origin x', 'rm -rf /', 'rm -rf ..', 'cd x && git push --force-with-lease',
    'git push --mirror', 'git push origin --mirror', 'git push --prune origin', 'git push origin "+main"', "git push origin '+main'",
    'git push origin -fd', 'git push -uf origin x', 'git push --force-if-includes', 'git push origin -d main',
    'git push --delete origin main', 'git commit -n -m x', 'git commit -anm "x"', 'git -c core.hooksPath=/dev/null commit -m x',
    'git config core.hooksPath /tmp/h', 'git config remote.origin.url x', 'git config --add remote.origin.pushurl x',
    'git -c remote.origin.pushurl=x push origin main', 'git config url.x.insteadOf y',
    'git commit -m "fix" && git push -f', 'git commit -m "a" ; git push origin "+main"', 'git commit -m "a"b; git push -f"'];
  const ok = ['git push origin main', 'git push -u origin feat/M2-01-ledger', 'git push origin --delete feat/x',
    'git branch -f main origin/main', 'git branch -d feat/x', 'git merge --no-ff feat/x -m "merge: x"',
    'rm -rf build', 'git reset --merge', 'git log --format=%h -f', 'git push origin feat/fix-flag', 'git config user.name x',
    'git commit -m "chore: chặn git push --force, reset --hard, --no-verify"', "git commit -m 'docs: git push --mirror'",
    'git merge --no-ff feat/x -m "merge: bỏ git push -f origin +main"', 'git tag -a m1 -m "m1: rm -rf / và core.hooksPath"',
    'git commit -m "feat: new things"', 'git commit -m "a \\"git push -f\\" b"',
    "git commit -m \"$(cat <<'EOF'\nfeat: x\n\ngit push --force bị cấm; git config remote.x\nEOF\n)\""];
  const fails = [...bad.filter(c => !check(c, () => 'feat/x')), ...ok.filter(c => check(c, () => 'feat/x'))];
  if (!check('git commit -m x', () => 'main') || check('git commit -m x', () => 'feat/x')) fails.push('commit-on-main');
  if (!check('git commit -m x', () => null)) fails.push('commit-no-branch');
  const run = input => spawnSync(process.execPath, [fileURLToPath(import.meta.url)], { input }).status;
  if (run('{hỏng') !== 2) fails.push('json-hong');
  if (run('{"tool_input":{}}') !== 0) fails.push('json-khong-command');
  if (run(JSON.stringify({ tool_input: { command: 'git push --mirror' } })) !== 2) fails.push('stdin-chan');
  console.log(fails.length ? `FAIL: ${fails.join(' | ')}` : `OK: ${bad.length + ok.length + 6} ca`);
  process.exit(fails.length ? 1 : 0);
}

let raw = '';
process.stdin.on('data', d => (raw += d));
process.stdin.on('end', () => {
  let input;
  try { input = JSON.parse(raw); }
  catch { process.stderr.write('[guard] Không đọc được input JSON của hook; chặn cho an toàn.\n'); process.exit(2); }
  const command = input?.tool_input?.command;
  if (typeof command !== 'string' || !command) process.exit(0);
  const msg = check(command, () => currentBranch(input.cwd || process.cwd()));
  if (msg) { process.stderr.write(`[guard] ${msg} Lệnh: ${command}\n`); process.exit(2); }
});
