#!/usr/bin/env bash
# push_github.sh — 把 SubX SubTitle Tool 备份/推送到 GitHub
#
# 用法:
#   export GH_TOKEN=ghp_xxxxxxxx        # 需要 repo 权限
#   bash scripts/push_github.sh                      # 推到默认仓库
#   bash scripts/push_github.sh myuser/my-repo main  # 指定仓库与分支
#
# 特性:
#   - 自动排除大文件（239MB 模型 / 52MB AAR / APK），用 .gitignore + 体积守卫双保险
#   - 首次运行自动 git init 并建首个 commit
#   - 用 token 拼 HTTPS remote，避免交互式登录
#   - 推送前做一次「敏感信息扫描」，命中即中止
set -euo pipefail

REPO_SLUG="${1:-}"
BRANCH="${2:-main}"

cd "$(dirname "$0")/.."
ROOT="$(pwd)"
echo "==> repo root: $ROOT"

# ---------- 0. 必填检查 ----------
if [ -z "$REPO_SLUG" ]; then
  echo "!! 请传仓库名，例如: bash scripts/push_github.sh myuser/subx-subtitle-tool" >&2
  exit 2
fi
if [ -z "${GH_TOKEN:-}" ]; then
  echo "!! 请先 export GH_TOKEN=ghp_xxx （GitHub → Settings → Developer settings → Personal access tokens）" >&2
  exit 2
fi

# ---------- 1. 大文件守卫：任何 >20MB 的已跟踪文件直接拦下 ----------
MAX_MB=20
BIG=$(find . -type f -size +${MAX_MB}M \
        -not -path './.git/*' \
        -not -path './build/*' \
        -not -path './app/build/*' \
        -not -path './.gradle/*' 2>/dev/null || true)
if [ -n "$BIG" ]; then
  echo "!! 发现超过 ${MAX_MB}MB 的文件，GitHub 会拒收。先移走或加入 .gitignore：" >&2
  echo "$BIG" | while read -r f; do
    [ -n "$f" ] && echo "   $(du -h "$f" | cut -f1)  $f" >&2
  done
  echo "   提示：libs/*.aar、assets/models/*.onnx 已由 scripts/fetch_deps.sh 负责拉取" >&2
  exit 3
fi

# ---------- 2. 敏感信息扫描 ----------
echo "==> 扫描敏感信息…"
PATTERNS='ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|-----BEGIN [A-Z ]*PRIVATE KEY-----|xox[baprs]-[A-Za-z0-9-]{10,}'
HITS=$(grep -rInE "$PATTERNS" . \
        --exclude-dir=.git --exclude-dir=build --exclude-dir=.gradle \
        --exclude-dir=snapshots 2>/dev/null || true)
if [ -n "$HITS" ]; then
  echo "!! 检测到疑似密钥，已中止推送。请先清理：" >&2
  echo "$HITS" | head -20 >&2
  exit 4
fi
echo "    clean"

# ---------- 3. git init / 配置 ----------
if [ ! -d .git ]; then
  echo "==> git init"
  git init -q
  git symbolic-ref HEAD "refs/heads/$BRANCH"
fi

git config user.name  "${GIT_USER_NAME:-SubX Bot}"
git config user.email "${GIT_USER_EMAIL:-subx-bot@users.noreply.github.com}"

# ---------- 4. remote ----------
REMOTE_URL="https://x-access-token:${GH_TOKEN}@github.com/${REPO_SLUG}.git"
if git remote get-url origin >/dev/null 2>&1; then
  git remote set-url origin "$REMOTE_URL"
else
  git remote add origin "$REMOTE_URL"
fi

# ---------- 5. 提交 ----------
git add -A
if git diff --cached --quiet; then
  echo "==> 没有变更，跳过提交"
else
  MSG="${COMMIT_MSG:-chore: backup SubX SubTitle Tool ($(date -u +%Y-%m-%dT%H:%M:%SZ))}"
  git commit -q -m "$MSG"
  echo "==> committed: $MSG"
fi

# ---------- 6. 推送 ----------
echo "==> push -> $REPO_SLUG ($BRANCH)"
git push -u origin "HEAD:$BRANCH"

echo
echo "OK  https://github.com/${REPO_SLUG}/tree/${BRANCH}"
