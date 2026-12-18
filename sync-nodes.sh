#!/usr/bin/env bash
# Keep the test nodes on the same commit as GitHub (see DEVELOPMENT.md). Run from Git Bash on the workstation.
#   ./sync-nodes.sh               check that this checkout is pushed, then fast-forward every node to origin/main
#   ./sync-nodes.sh status        show each node's commit and anything not in git
#   ./sync-nodes.sh fetch NODE    copy NODE's changed and new files (results) into this checkout; NODE = server | wsl
# Nodes: the CPU server (ssh) and the WSL GPU node. Override with SERVER= / WSL_DISTRO= (empty skips one).
set -uo pipefail
SERVER=${SERVER-ryozen@192.168.0.13}
WSL_DISTRO=${WSL_DISTRO-Ubuntu}
DIR=${NODE_DIR:-/data/jvmos}
cd "$(dirname "$0")"

# run stdin as a bash script on a node
on() {
  case $1 in
    server) ssh "$SERVER" bash -s;;
    wsl)    wsl.exe -d "$WSL_DISTRO" -u liang -- bash -s;;
  esac
}
nodes=()
[ -n "$SERVER" ] && nodes+=(server)
[ -n "$WSL_DISTRO" ] && command -v wsl.exe >/dev/null && nodes+=(wsl)

case ${1:-pull} in
status)
  echo "== local $(git rev-parse --short HEAD)"; git status --short
  for n in "${nodes[@]}"; do echo "== $n"; on $n <<< "cd $DIR && git rev-parse --short HEAD && git status --short"; done
  ;;
fetch)
  n=${2:?server or wsl}
  on $n <<< "cd $DIR && git ls-files -mo --exclude-standard -z | tar --null -cf - -T -" | tar -xf -
  git status --short | head -30
  ;;
pull)
  git fetch -q origin
  if [ -n "$(git status --porcelain)" ] || [ "$(git rev-parse HEAD)" != "$(git rev-parse origin/main)" ]; then
    echo "local checkout is not clean or not equal to origin/main: commit and push first" >&2
    git status --short -b | head -20 >&2
    exit 1
  fi
  want=$(git rev-parse --short HEAD)
  for n in "${nodes[@]}"; do
    echo "== $n"
    # Files the node produced and the workstation has since committed (via fetch) are identical to the incoming
    # version: drop the node's copy so the fast-forward can go ahead. Anything else stops the pull.
    on $n <<EOF
cd $DIR && git fetch -q origin || exit 1
git diff --name-only HEAD origin/main | while IFS= read -r f; do
  [ -f "\$f" ] || continue
  git cat-file -e "origin/main:\$f" 2>/dev/null || continue
  if git show "origin/main:\$f" | cmp -s - "\$f"; then
    if git ls-files --error-unmatch "\$f" >/dev/null 2>&1; then git checkout -q -- "\$f"; else rm -f "\$f"; fi
  fi
done
git merge -q --ff-only origin/main && echo "\$(git rev-parse --short HEAD) (want $want)"; git status --short
EOF
  done
  ;;
*) sed -n 2,6p "$0"; exit 2;;
esac
