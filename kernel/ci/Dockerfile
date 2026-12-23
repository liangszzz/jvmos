# A clean machine that can build and test the kernel; the CI and a local run use the same one. From the repository root:
#   docker build -t jvmos-kernel-ci kernel/ci
#   docker run --rm --device /dev/kvm -v "$PWD":/src:ro jvmos-kernel-ci
# The run works on a copy of the checkout, so it starts without build output and leaves the checkout as it was.
FROM eclipse-temurin:25-jdk-noble
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      bc build-essential console-setup-linux curl dosfstools e2fsprogs fdisk git grub-common grub-efi-amd64-bin maven netcat-openbsd \
      ovmf procps python3 qemu-system-x86 unzip && rm -rf /var/lib/apt/lists/*
CMD ["bash", "-c", "git config --global --add safe.directory '*' && git clone -q /src /work && /work/kernel/tools/check-deps.sh && /work/kernel/tests/run-all.sh"]
