### capacity (results/cpu-7b)
| mode | sessions open | resident in KV | in host tier | KV used / alloc | host tier MiB | TTFT p50 / p95 ms | oldest session back (ms) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| static | 8 (blocked) | 8 | 0 | 7719 / 12288 | 0 | 38836 / 40325 | - |
| unified | 12 (blocked) | 12 | 0 | 11642 / 12288 | 0 | 37499 / 39149 | - |
| shared | 89 (blocked) | 89 | 0 | 12119 / 12288 | 0 | 2831 / 3782 | - |
| jvmos | 200 (limit) | 87 | 113 | 12155 / 12288 | 801 | 2962 / 3792 | 3908 |

### load (results/cpu-7b)
| rate (sess/s) | engine | turns ok / failed sessions | gen tok/s | TTFT p50 / p95 / p99 ms | 1st turn p50 / p95 | later turns p50 / p95 | TPOT p50 ms | KV used mean / max % | max resident sessions | notes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 0.03 | static | 8 / 10 | 0.6 | 59277 / 133095 / 133095 | 70603 / 133095 | 2900 / 3543 | 821.8 | 14.8 / 62.2 | 8 |  |
| 0.03 | shared | 31 / 0 | 3.5 | 2594 / 3867 / 4404 | 2241 / 3533 | 2692 / 4404 | 239.0 | 7.8 / 11.4 | 3 |  |
| 0.03 | jvmos | 31 / 0 | 3.5 | 2570 / 3837 / 4384 | 2292 / 3621 | 2674 / 4384 | 239.7 | 7.8 / 11.4 | 3 |  |
| 0.06 | static | 2 / 27 | 0.0 | 189120 / 271644 / 271644 | 189120 / 271644 | NaN / NaN | 818.6 | 22.7 / 62.3 | 8 |  |
| 0.06 | shared | 58 / 0 | 6.2 | 3097 / 4939 / 5340 | 3288 / 4558 | 3026 / 4939 | 370.9 | 9.7 / 17.9 | 6 |  |
| 0.06 | jvmos | 58 / 0 | 6.2 | 3035 / 5065 / 6134 | 3136 / 5065 | 3024 / 4682 | 371.9 | 9.7 / 17.9 | 6 |  |
