repetitions: 1 (r1)

| run | n | batches | hit ratio | DB req/s | cache MiB | AI p95 s | recomputed | AI host MiB | AI rate | cache rate | heap shrinks | stall s |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| cal | 1 | 16.0 ± 0.0 | 0.853 ± 0.000 | 59.0 ± 0.0 | 399 ± 0 | 0.170 ± 0.000 | 0.000 ± 0.000 | 4267 ± 0 | 0.171 ± 0.000 | 0.530 ± 0.000 | 0.000 ± 0.000 | 0.000 ± 0.000 |

### per phase (A1 0-200 s, B 200-400 s, A2 400-600 s)

| run | n | batches A1 | batches B | batches A2 | slow reads A1 | slow reads B | slow reads A2 | product p95 ms A1 / B / A2 | stall s |
|---|---|---|---|---|---|---|---|---|---|
| cal | 1 | 10.0 / 11 | 0.0 / 36 | 6.0 / 10 | 0.153 ± 0.000 | 0.173 ± 0.000 | 0.159 ± 0.000 | 6 / 7 / 6 | 0.0 ± 0.0 |
