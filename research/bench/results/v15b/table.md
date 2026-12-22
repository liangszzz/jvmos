| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 1740 / 2593 | 36 / 36 | 0.581 | 154 | 86 | 205 | 0.48 / 2.05 | 0 | 0 | 94 | 446 | 11.935 | 2.24 | 1 |
| kv-cheap | 0.0 | 2217 / 2800 | 36 / 36 | 0.768 | 84 | 211 | 202 | 0.51 / 4.01 | 7 | 0 | 86 | 436 | 11.064 | 0.32 | 0 |
| kv-cheap-ssd | 0.0 | 2217 / 2718 | 36 / 36 | 0.768 | 84 | 212 | 205 | 0.50 / 2.38 | 0 | 53 | 64 | 1 | 0.000 | 0.32 | 0 |
| kv-svc-ssd | 0.0 | 1671 / 2527 | 36 / 36 | 0.554 | 157 | 66 | 204 | 0.49 / 2.44 | 0 | 15 | 78 | 1 | 0.000 | 2.33 | 1 |
