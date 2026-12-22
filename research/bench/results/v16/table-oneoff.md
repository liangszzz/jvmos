| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cal | 0.0 | 5918 / 8546 | 34 / 36 | 0.855 | 56 | 399 | 947 | 0.07 / 0.12 | 0 | 0 | 2662 | 3 | 0.184 | 0.35 | 0 |
| kv-svc-oneoff | 0.0 | 4506 / 5909 | 36 / 36 | 0.596 | 153 | 100 | 946 | 0.08 / 0.20 | 69 | 0 | 2319 | 3 | 0.175 | 2.56 | 3 |
| kv-cheap-oneoff | 0.0 | 4860 / 6063 | 36 / 36 | 0.794 | 79 | 263 | 946 | 0.09 / 0.23 | 149 | 0 | 2040 | 3 | 0.135 | 0.35 | 1 |
