# The experiments find their tool chain and their own root here: JVMOS is this directory, so the relative layout they
# were written for (bench/, prototypes/, k8s/, out/) is unchanged. The settings themselves are the repository's.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../env.sh"
export JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)
export KBUILD_OUTPUT=$JVMOS/out/kernel
