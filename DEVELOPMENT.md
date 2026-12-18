# Development workflow

GitHub (`liangszzz/jvmos`, branch `main`) is the only source of truth. Every copy of the repository is a plain clone
of it, with nothing else inside the checkout.

| where | path | role |
|---|---|---|
| workstation (Windows) | your clone | edit, build, commit, push |
| CPU server | `/data/jvmos` (any path works) | runs the benchmarks (`bench/`), k3s end to end |
| WSL GPU node | `/data/jvmos` (any path works) | runs the GPU benchmarks |

Every script finds the repository from its own location (`env.sh` sets `JVMOS` to the checkout it is in), so a
clone can live anywhere; `sync-nodes.sh` assumes `/data/jvmos` on the nodes (`NODE_DIR`).

Outside the checkout, on each node:
- `/data/models`: the GGUF models. `prototypes/v7/models` is a symlink to it, ignored by git.
- `/data/jdk/current`: the JDK that `env.sh` uses unless `JVMOS_JDK` is set (a symlink on the WSL node).
- `/data/src`: llama.cpp builds.

Build outputs inside the checkout are ignored by git and rebuilt on each node after a fresh clone:
- `lib/caffeine-3.3.1.jar`: copied from the workstation's Maven repository (`~/.m2/repository/com/github/ben-manes/caffeine/caffeine/3.3.1/`).
- `out/v12`, `out/v13`: `bash bench/v12/build.sh`, `bash bench/v13/build.sh` (needed by `bench/v15/v15.sh` and later).

## The loop
1. Change code on the workstation, commit, `git push`.
2. `./sync-nodes.sh` (Git Bash): checks that the workstation is clean and equal to `origin/main`, then fast-forwards
   both nodes. `./sync-nodes.sh status` shows each node's commit and anything not in git.
3. Run the benchmark on a node. Results are written under `bench/results/`.
4. `./sync-nodes.sh fetch server` (or `wsl`) copies the node's new and changed files into the workstation checkout.
   Commit and push them, then run `./sync-nodes.sh` again: files that are now committed with the same content are
   dropped on the node before the fast-forward, so it ends clean.

Nodes never commit and hold no GitHub credentials. A node with local changes stops `git pull --ff-only`, so the
change is noticed instead of lost.

Before 2026-12-18 the history lived only on the server; it is kept in `/data/backup/jvmos/history-pre-github.bundle`
there (`git clone history-pre-github.bundle` to look at it).
