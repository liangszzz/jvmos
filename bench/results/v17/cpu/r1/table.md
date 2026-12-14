| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 1737 / 2556 | 36 / 36 | 0.622 | 130 | 89 | 204 | 0.50 / 2.99 | 3 | 0 | 83 | 484 | 17.616 | 1.12 | 0 |
| kv-cheap | 0.0 | 2230 / 2732 | 36 / 36 | 0.767 | 85 | 210 | 202 | 0.51 / 3.91 | 6 | 0 | 88 | 467 | 16.489 | 0.32 | 0 |
