### results/v8-cpu-local

| run | rate | job s | update visible s | train tok/s | TTFT p50/p95 during job | TPOT p50/p95 during job | TTFT p50/p95 outside | TPOT p50/p95 outside | knows (service) | GPU device peak MiB | RSS MiB (+trainer) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| none-r0.3 | 0.3 | 0.0 | - | 0 | - / - | - / - | 197 / 279 | 52.3 / 60.8 | false | -1 | 2201 |
| naive-r0.3 | 0.3 | 122.4 | 122.4 | 67 | 220 / 317 | 61.3 / 69.7 | 204 / 400 | 52.7 / 68.0 | false | -1 | 2865 |
| broker-r0.3 | 0.3 | 184.1 | 184.1 | 44 | 217 / 1 860 | 51.0 / 81.3 | 214 / 468 | 53.5 / 63.7 | false | -1 | 2864 |
| separate-r0.3 | 0.3 | 122.4 | 123.7 | 67 | 217 / 326 | 62.1 / 69.4 | 201 / 324 | 53.3 / 62.4 | false (after redeploy: false) | -1 | 1947 + 2528 |

