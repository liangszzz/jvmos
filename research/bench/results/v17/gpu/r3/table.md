| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 4571 / 5911 | 36 / 36 | 0.721 | 106 | 181 | 946 | 0.08 / 0.21 | 126 | 0 | 2086 | 3 | 0.204 | 0.73 | 5 |
| kv-svc-oneoff | 0.0 | 4519 / 5920 | 36 / 36 | 0.645 | 132 | 134 | 946 | 0.08 / 0.19 | 95 | 0 | 2216 | 3 | 0.209 | 1.42 | 3 |
| kv-cheap | 0.0 | 4882 / 6068 | 36 / 36 | 0.803 | 75 | 285 | 946 | 0.08 / 0.22 | 140 | 0 | 2037 | 3 | 0.170 | 0.34 | 1 |
