| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 4563 / 5851 | 36 / 36 | 0.705 | 115 | 165 | 945 | 0.09 / 0.24 | 111 | 0 | 2135 | 3 | 0.191 | 0.78 | 5 |
| kv-svc-oneoff | 0.0 | 4567 / 5912 | 36 / 36 | 0.687 | 115 | 158 | 946 | 0.08 / 0.20 | 109 | 0 | 2168 | 3 | 0.199 | 0.89 | 3 |
| kv-cheap | 0.0 | 4827 / 6126 | 36 / 36 | 0.796 | 78 | 268 | 946 | 0.09 / 0.22 | 132 | 0 | 2030 | 3 | 0.180 | 0.34 | 1 |
