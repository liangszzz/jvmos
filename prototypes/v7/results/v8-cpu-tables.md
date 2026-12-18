### results/v8-cpu

| run | rate | job s | update visible s | train tok/s | TTFT p50/p95 during job | TPOT p50/p95 during job | TTFT p50/p95 outside | TPOT p50/p95 outside | knows (service) | GPU device peak MiB | RSS MiB (+trainer) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| none-r0.3 | 0.3 | 0.0 | - | 0 | - / - | - / - | 340 / 578 | 65.3 / 91.7 | false | -1 | 2006 |
| naive-r0.3 | 0.3 | 138.5 | 138.5 | 59 | 686 / 1 204 | 141.6 / 195.1 | 365 / 706 | 68.7 / 96.2 | false | -1 | 2669 |
| broker-r0.3 | 0.3 | 469.5 | 469.5 | 17 | 409 / 3 531 | 79.5 / 158.0 | 273 / 389 | 56.2 / 62.2 | false | -1 | 2669 |
| separate-r0.3 | 0.3 | 139.0 | 141.1 | 59 | 787 / 1 516 | 166.5 / 225.2 | 392 / 622 | 87.8 / 117.3 | false (after redeploy: false) | -1 | 2010 + 2339 |

