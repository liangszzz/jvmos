| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 1818 / 2554 | 36 / 36 | 0.615 | 141 | 95 | 204 | 0.48 / 2.19 | 0 | 0 | 93 | 480 | 17.934 | 1.31 | 1 |
| kv-cheap | 0.0 | 2219 / 2768 | 36 / 36 | 0.767 | 84 | 210 | 202 | 0.52 / 3.96 | 6 | 0 | 88 | 465 | 16.319 | 0.32 | 0 |
