# 把 ARM 版 jvmos 放到 Oracle 免费机器

> **没有在真实的 Oracle 机器上试过。** 镜像只在本机的 QEMU 模拟里启动过。步骤按 Oracle 文档写，有些按钮的名字可能已经变了。
> 不要用它放重要的东西；试的时候新建一台机器，不要动已有的。

## 先知道这几件事

- 免费额度（文档 2026 年 12 月的说法）：A1 机型合计 2 个 OCPU、12 GB 内存；块存储合计 200 GB；对象存储 20 GB。
- 一台机器的启动盘最小约 50 GB。镜像本身约 50 MB，导入后会自动变大，多出来的空间 jvmos 不用。
- 免费机器连续 7 天很闲（CPU、网络、内存都低于 20%），Oracle 可能会收回。
- jvmos 没有 SSH，也不能登录进去。只能从网络访问应用，从串口看日志。
- 换应用就是做一个新镜像、重新导入、新建机器。

## 步骤

1. **准备镜像**：用现成的 `jvmos-arm64-oracle.qcow2`，它启动后在 8080 端口跑一个示例网页。想跑自己的应用，先看下面一节。
2. **上传**：控制台打开 Object Storage，新建一个 bucket（保持私有），把 `.qcow2` 传进去。
3. **导入**：Compute → Custom images → **Import image**。
   - Operating system 选 **Linux**
   - 选 **Import from an Object Storage bucket**，再选刚传的文件
   - Image type 选 **QCOW2**
   - Launch mode 选 **Paravirtualized mode**（ARM 机型只支持这个）
   - 点 **Import image**，等状态变成 **Available**
4. **加上 ARM 机型**：打开这个镜像 → **Edit details**，在兼容机型里加上 **VM.Standard.A1.Flex** → **Save changes**。
5. **检查镜像能力**（Image capabilities）：固件是 **UEFI_64**；启动盘和网卡都是 **PARAVIRTUALIZED**。网卡那项如果有 **VFIO**，把它去掉。
6. **新建机器**：Compute → Instances → Create instance。
   - Image 选刚导入的自定义镜像，Shape 选 **VM.Standard.A1.Flex**，先用 1 个 OCPU、6 GB
   - 网络选公有子网，并分配公网 IPv4
   - SSH 密钥用不上，可以选不添加
7. **放行端口**：在这个子网的 Security List 里加一条入站规则：TCP，目标端口 8080。来源填你自己的 IP，比全部放开稳妥。
8. **打开** `http://公网IP:8080/`，应当看到 `Hello from aarch64, ...`。

## 看日志

机器页面 → Console connection → 用 Cloud Shell 打开串口。连上以后再重启一次机器，才能看到从头开始的输出。正常时会依次出现：

```
jvmos: started by UEFI
jvmos: arm64: Neoverse-N1, ...
jvmos: virtio-scsi ..., MSI-X
jvmos: root file system: partition 2 of a SCSI disk, 400 MiB
[jvmos] dhcp: ...
HTTP server on port 8080
```

没起来的话，把串口里的全部输出留下来，停在哪一行最有用。

## 跑自己的应用

需要 Linux 或 WSL，装好 `python3`、`qemu-utils`、`unzip`。应用是一个带 Main-Class 的 jar，监听 8080。

- 用试用包：`./oracle.sh my.jar`，得到 `my-oracle.qcow2`。
- 从源码：`tools/mkapp.sh -o app.img my.jar`，再 `APP=app.img DATA=1G tools/mkdisk-arm64.sh`。

镜像里有完整的应用和配置，也包括密码一类的内容，所以 bucket 要保持私有。

## 不想要了

删掉机器时勾选一起删除启动盘，再删自定义镜像和 bucket 里的文件，免得占额度。

## 来源

- 导入镜像：<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/importingcustomimagelinux.htm>、<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/custom-images-import.htm>。文档要求“BIOS 启动、MBR”，没有单独说 ARM；下面 FreeBSD 的例子用的是 UEFI。
- 兼容机型：<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/custom-images-edit.htm>
- 镜像能力：<https://docs.oracle.com/en-us/iaas/Content/Compute/Tasks/configuringimagecapabilities.htm>
- 免费额度：<https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm>
- 去掉 VFIO、加机型、固件选 UEFI_64 的经验：<https://people.freebsd.org/~dch/posts/2021-07-02-oci-bringup>
