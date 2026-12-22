| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 1709 / 2590 | 36 / 36 | 0.596 | 136 | 73 | 204 | 0.52 / 4.24 | 8 | 0 | 78 | 489 | 18.626 | 1.31 | 1 |
| kv-cheap | 0.0 | 2227 / 2689 | 36 / 36 | 0.770 | 83 | 215 | 202 | 0.50 / 4.02 | 6 | 0 | 86 | 464 | 16.283 | 0.32 | 0 |
