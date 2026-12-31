# 用 jvmos 替代容器里的 JVM

节点仍是普通 Linux，Docker 和 K8s 照常调度、发布、看日志。区别只在容器里：`java` 命令启动的不是一个 JVM 进程，而是一台 QEMU 虚拟机，里面由 jvmos 直接运行你的应用。

**容器和 Pod 不需要特权，只需要 `/dev/kvm`。**

> 研究原型。测过什么、没测什么见文末。

## 两种用法

| | 用 jvmos 做基础镜像 | 换运行时 |
| --- | --- | --- |
| 应用镜像 | 把 `FROM` 改成 `jvmos-runtime` | 不改，任何带 `java` 的镜像 |
| 切换方式 | 重新构建镜像 | Pod 里写 `runtimeClassName: jvmos`，或 `docker run --runtime jvmos` |
| 节点上要装什么 | 不用装；K8s 里需要一个设备插件来分配 `/dev/kvm` | 运行时（DaemonSet，自己要特权，会重启一次 containerd） |
| 适合 | 先试一个应用 | 整个集群长期使用 |

先构建镜像（在仓库根目录，只需要 Docker）：

```bash
docker build -t jvmos-runtime -f kernel/container/Dockerfile .
```

## Docker

```dockerfile
FROM jvmos-runtime
COPY app.jar /app/app.jar
CMD ["java", "-jar", "/app/app.jar"]
```

```bash
docker build -t hello:1 .
docker run --rm --device /dev/kvm -m 1g --cpus 2 -p 8080:8080 hello:1
docker exec <容器> jvmos info      # 内存、堆、GC、连接数；其他命令见 `jvmos`
```

不改镜像，换运行时（要 root，会重启 Docker）：

```bash
sudo kernel/container/docker-runtime.sh
docker run --rm --runtime jvmos -m 1g --cpus 2 -p 8080:8080 <你现有的 Java 镜像>
```

以非 root 用户运行时，要能读写 `/dev/kvm`：第一种用法加 `--group-add $(stat -c %g /dev/kvm)`；K8s 里写在 `securityContext.supplementalGroups`；第二种用法由运行时处理。

## K8s

节点要有 `/dev/kvm`：物理机，或开了嵌套虚拟化的云主机。先把 `jvmos-runtime` 推到集群能拉取的私有仓库，并替换清单里的镜像名。

### 用 jvmos 做基础镜像

```bash
kubectl apply -f kernel/container/k8s/kvm-device-plugin.yaml   # 每个集群一次
kubectl apply -f kernel/container/k8s/app.yaml                 # 示例应用，换成你的镜像
```

- 设备插件把 `/dev/kvm` 登记成资源 `devic.es/kvm`，Pod 在 `limits` 里写 `devic.es/kvm: 1` 就能拿到，不用 `privileged`，也不用 `hostPath`。它是第三方项目 [generic-device-plugin](https://github.com/squat/generic-device-plugin)，清单里锁定了镜像摘要。
- 没有 `/dev/kvm` 的节点不登记这个资源，Pod 不会被调度过去。

### 换运行时

```bash
kubectl apply -f kernel/container/k8s/runtime.yaml             # 每个集群一次
```

```yaml
spec:
  runtimeClassName: jvmos      # 应用镜像和其余配置都不变；删掉这一行就回到普通容器
```

- DaemonSet 把文件放到节点的 `/opt/jvmos`，在 containerd 配置里加一段并重启它，已在运行的容器不受影响。支持 `/etc/containerd/config.toml`（kubeadm、kind）和 k3s。
- 只有安装用的 DaemonSet 有特权，应用 Pod 没有；能通过 Pod 安全标准的 `baseline` 级别。
- 同一个 Pod 里没有 `java` 的容器（边车、初始化容器）仍是普通容器。
- 部分节点没有 KVM 时，给节点打标签，并在 DaemonSet 和 RuntimeClass 里写上 `nodeSelector`。
- 卸载：先停掉使用它的 Pod，再运行（第三条对每个节点做一次）：

  ```bash
  kubectl delete daemonset -n jvmos-system jvmos-runtime
  kubectl delete runtimeclass jvmos
  kubectl debug node/<节点> --image=jvmos-runtime --profile=sysadmin -- /opt/jvmos/install.sh /host --remove
  ```

## 和普通 Java 容器逐项对比

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 环境变量 | 可用 | 包括来自 ConfigMap、Secret 和字段引用的 |
| ConfigMap、Secret 文件 | 可用 | 改动后，运行中的应用能读到新内容；但没有文件变更通知，要靠应用自己轮询 |
| 卷 | 可用 | 持久卷、`emptyDir`、只读挂载；和边车共享文件可以。不支持可写的共享内存映射（报错，不会丢数据），文件锁不跨容器 |
| 日志 | 可用 | 标准输出和标准错误分开，不丢行、不乱序 |
| 停止信号 | 可用 | SIGTERM 触发关闭钩子，退出码 143；SIGQUIT 打印线程 |
| 退出码 | 可用 | `System.exit(n)`、未捕获异常、`-XX:+ExitOnOutOfMemoryError` |
| CPU 和内存限制 | 可用 | 虚拟机的 CPU 数是限额向上取整，内存是限额减 96 MiB；限额小于 352 MiB 时拒绝启动 |
| 指标 | 可用 | `kubectl top` 看到的是整台虚拟机的占用；JVM 内部指标用 `jvmos metrics`（Prometheus 格式） |
| HTTP、TCP 探针 | 可用 | |
| 命令式探针、`kubectl exec` | 部分 | 命令在外层容器里运行，看不到应用的进程；镜像自带的 `curl localhost` 这类检查可用。看应用用 `jvmos` 命令 |
| Service、集群 DNS、`hostAliases` | 可用 | |
| 边车 | 可用 | 双方都能用 `localhost` 访问对方；`JVMOS_NET=tap` 时应用访问不到边车的 `localhost` |
| `kubectl port-forward` | 可用 | |
| 非 root、只读根文件系统、去掉全部权限 | 可用 | |
| IPv6 | 可用 | 双栈和纯 IPv6，不用设置，跟着容器的地址走。细节见下面「IPv6」 |
| 启动子进程、`jcmd`、`jstack` | 不支持 | 虚拟机里没有别的进程；用 `jvmos threads`、`jvmos heapdump` |
| 原生库 | 部分 | 用镜像里的 `.so`，但 glibc 固定是 jvmos 自带的 2.39；要求更新 glibc 的库加载失败，Alpine（musl）的原生库不能用 |
| Java 版本 | 固定 25 | 不用镜像里的 JVM；`java -version` 显示的也是 25 |

## 设置

都是容器的环境变量：

| 变量 | 默认 | 作用 |
| --- | --- | --- |
| `JVMOS_MEMORY`、`JVMOS_CPUS` | 按容器限额 | 虚拟机大小，例如 `768M`、`2` |
| `JVMOS_NET` | `user` | `user`：不需要任何权限；IPv4 客户端显示真实地址，从容器自己的 `localhost` 来的显示为 `10.0.2.2`，IPv6 客户端显示为代号。`tap`：虚拟机直接用 Pod 的 IP，更快，IPv4 和 IPv6 客户端都是真实地址 |
| `JVMOS_DNS` | 容器的 `resolv.conf` | 指定 DNS 服务器，逗号分隔；带端口的 IPv6 写成 `[fd00::1]:53` |
| `JVMOS_UNSAFE=1` | 关 | 允许应用使用 `sun.misc.Unsafe` |
| `JVMOS_ADMIN_PORT` | 19900 | `jvmos` 命令用的端口，和应用冲突时才改 |
| `JVMOS_VERBOSE=1` | 关 | 显示内核日志 |
| `JVMOS_PCAP=/tmp/x.pcap` | 关 | 记录网络包的头部，用 Wireshark 或 `tests/pcap-gaps.py` 查看；只用于 `user` |
| `JVMOS_ACCEL=tcg` | `kvm` | 不用 KVM，只适合试用：很慢，JVM 偶尔会崩溃 |

`JVMOS_NET=tap` 需要 `NET_ADMIN` 权限和 `/dev/net/tun`：

- Docker：`--cap-add NET_ADMIN --device /dev/net/tun`。
- `runtimeClassName: jvmos`：节点的 `/etc/jvmos/runtime.json` 写 `{"tap": true}` 后，由运行时提供，Pod 不用声明。权限只作用于 Pod 自己的网络，网络接好后就丢掉。

## IPv6

容器或 Pod 有 IPv6 地址就会用上，两种用法、两种网络都一样：入站访问、应用外连、AAAA 记录、IPv6 的 DNS 服务器、`hosts` 文件、Service、探针和 `kubectl port-forward`。

| | `user`（默认） | `tap` |
| --- | --- | --- |
| 应用看到的 IPv6 客户端 | `198.18.x.x` 或 `198.19.x.x` 的代号，每个客户端一个 | 真实地址 |
| 应用自己的地址（`NetworkInterface`、主机名） | Pod 的地址 | Pod 的地址 |

- **按 IPv6 客户端地址做限流、白名单或审计的应用要用 `tap`**，或者从入口代理加的 `X-Forwarded-For` 里取。
- 双栈里同一个名字先返回 IPv4，和普通 JVM 一样；`-Djava.net.preferIPv6Addresses=true` 可以反过来。
- 纯 IPv6 的 Pod 里只查 AAAA，不查 A；访问 IPv4 地址立即报 `Network is unreachable`。
- 不支持：应用使用 IPv6 组播、IPv6 分片（超过 1452 字节的 UDP 包发不出去，IPv4 是 1472）、接口上的多个 IPv6 地址（只用第一个非临时的全局地址）。
- `tap` 接在 Docker 自建网络上时，仍然要用 `JVMOS_DNS` 指定 DNS，和 IPv4 相同。

## 代价

同一个 Spring Boot 镜像，2 CPU、1 GiB，CI 的 KVM 机器（嵌套虚拟化），完整数据和条件见 `docs/history.md`：

| | 普通容器 | jvmos 默认网络 | jvmos `tap` |
| --- | --- | --- | --- |
| 带计算的请求，每秒 | 4972 | 4063 | 4475 |
| 其 p99 | 14.8 ms | 3.9 ms | 3.3 ms |
| 小响应、32 连接，每秒 | 61958 | 26595 | 36420 |
| 64 KB 响应，每秒 | 9246 | 1885 | 3535 |
| `docker run` 到首个响应 | 2.83 s | 4.06 s | 4.16 s |
| 压测后占用内存 | 165 MiB | 441 MiB | 482 MiB |

## 测过什么

- **真 KVM**（GitHub Actions）：上面标“可用”的项目，两种用法，两种网络；Docker 28，K8s 1.30、1.34、1.37，containerd 1.7、2.2、2.3，kind 和 k3s。
- **IPv6**，同样在真 KVM 上：Docker 的双栈网络和纯 IPv6 网络、按 Calico 的方式手工接的网络；kind 双栈、kind 纯 IPv6、k3s 双栈。
- **只在软件模拟下测过**：`-javaagent:`。
- **没测**：真正的 Calico、Cilium 等网络插件，访问公网的 IPv6 地址，物理机、多节点集群、云厂商的节点镜像、CRI-O、几小时以上的连续运行、滚动发布。

```bash
kernel/tests/container-test.sh          # Docker；RUNTIME=jvmos 加测换运行时
sudo kernel/tests/container-ip6-test.sh # Docker 里的 IPv6
kernel/tests/k8s-test.sh                # 自己建一个 kind 集群，测完删掉；CLUSTER=k3s 用本机的 k3s；FAMILY=dual 或 ipv6
sudo kernel/tests/container-bench.sh    # 和普通容器比性能
```
