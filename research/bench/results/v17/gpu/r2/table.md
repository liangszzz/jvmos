| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| kv-svc | 0.0 | 4559 / 5893 | 36 / 36 | 0.713 | 110 | 171 | 946 | 0.08 / 0.22 | 118 | 0 | 2114 | 3 | 0.197 | 0.71 | 6 |
| kv-svc-oneoff | 0.0 | 4577 / 5893 | 36 / 36 | 0.693 | 112 | 167 | 946 | 0.08 / 0.20 | 114 | 0 | 2159 | 3 | 0.200 | 0.91 | 3 |
| kv-cheap | 0.0 | 4831 / 6149 | 36 / 36 | 0.797 | 77 | 271 | 946 | 0.08 / 0.21 | 140 | 0 | 2006 | 3 | 0.165 | 0.34 | 1 |
