# K3b: jvmos 0.2.1 end to end on k8s, through Services, with caches that fill

K3 checked the 0.2.0 wiring, but it had two gaps:
- the caches stayed at ~6 MiB, so the shrink path never ran on k8s;
- the load generator kept the deleted pod's IP, so every error was on that pod.

K3b closes both.

## Setup
`sudo env VALUE_CHARS=4096 PRODUCT_RPS=150 KEYS=100000 product/k8s/e2e.sh 2000M 240` (0.2.1 images and chart,
`kvBudget: cheap`, `priceUnit: rate`).
- **One Service per pod** (`e2e1..3`, selector `jvmos.io/vm`). The load generator targets the Service ClusterIPs.
- Product values are 4 096 characters (~8 KiB per entry) over 100 000 keys at 150 reads/s per pod, so the caches grow
  into the heap. Otherwise as K3.
- e2e3 is deleted at 120 s and recreated.

## Results
| check | result |
|---|---|
| discovery | `k8s-list` at 0.9 s; the 3 pods at 10.2 s; the recreated e2e3 at 143.1 s |
| admission | 40 admits, 23 holds by the heap check |
| elastic memory | 226 `kvbudget` decisions; caches 47–59 MiB at the end, with known prices (0.7 and 1.3 ms/s/MiB) |
| heap shrink on k8s | **1**: at 85.6 s on e2e3, the heap check held a batch, and the agent shrank that JVM's cache to make room |
| errors | only on e2e3, between 110 and 140 s (its deletion and restart): 1 069 of 141 159 requests |
| recreated pod | after 140 s, e2e3 served 21 143 requests through its Service, all 200 |
| e2e1, e2e2 | 0 errors |
| node | cgroup mean 1 049, peak 1 570 MiB under `memory.high` 2 000 MiB |

## Findings
1. Traffic follows a recreated pod. The only errors are the ~30 s while it is gone, which the K2 / K3 load generator
   turned into errors for the rest of the run.
2. The cache shrink path runs on k8s:
   - the node agent sets budgets on caches that hold real memory;
   - the heap check holds batches when a JVM's heap is full;
   - once, the agent shrank a cache in the heap so that a batch could be admitted.

## Limits
Single node, one run. How much elastic memory is worth against tuned static sizes is V18's question, not K3b's.
