| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cal | 0.0 | 5918 / 8546 | 34 / 36 | 0.855 | 56 | 399 | 947 | 0.07 / 0.12 | 0 | 0 | 2662 | 3 | 0.184 | 0.35 | 0 |
| fixed (AI stopped) | 333.3 | 5954 / 6178 | 17 / 36 | 0.854 | 18 | 399 | – | – | – | – | nan | nan | – | 0.11 | 0 |
| kv-svc | 0.0 | 4590 / 5878 | 36 / 36 | 0.700 | 117 | 178 | 946 | 0.08 / 0.23 | 119 | 0 | 2106 | 3 | 0.158 | 0.92 | 6 |
| kv-cheap | 0.0 | 4830 / 6117 | 36 / 36 | 0.798 | 77 | 274 | 946 | 0.08 / 0.22 | 145 | 0 | 2017 | 3 | 0.138 | 0.33 | 2 |
| kv-cheap-ssd | 0.0 | 4768 / 5974 | 36 / 36 | 0.817 | 69 | 310 | 946 | 0.09 / 0.24 | 0 | 206 | 1779 | 1 | 0.063 | 0.34 | 3 |
| kv-svc-ssd | 0.0 | 4673 / 5914 | 36 / 36 | 0.716 | 109 | 210 | 946 | 0.09 / 0.21 | 0 | 132 | 2077 | 1 | 0.070 | 1.11 | 4 |
