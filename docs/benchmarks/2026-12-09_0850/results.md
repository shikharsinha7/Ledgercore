32 VUs, 60 s per run, 1000 accounts per run.

| Strategy | Traffic | VUs | Posted/s | p50 ms | p99 ms | Failed attempts | 503s | Wrong outcomes | Runs |
|---|---|---|---|---|---|---|---|---|---|
| PESSIMISTIC | uniform | 32 | 812.9 (773.5-815.1) | 33.1 (31.9-34.2) | 93.0 (91.6-105.1) | 0 | 0 | 0 | 3 |
| OPTIMISTIC | uniform | 32 | 728.1 (709.8-786.5) | 39.7 (35.4-41.2) | 115.4 (108.5-117.0) | 1785 | 0 | 0 | 3 |
| SERIALIZABLE | uniform | 32 | 664.2 (651.1-723.5) | 44.0 (38.7-44.6) | 134.5 (133.9-147.2) | 2866 | 24 | 0 | 3 |
| PESSIMISTIC | hot | 32 | 393.1 (368.2-406.3) | 58.1 (57.3-61.1) | 411.1 (407.0-471.4) | 0 | 0 | 0 | 3 |
| OPTIMISTIC | hot | 32 | 230.3 (229.7-235.6) | 19.3 (19.2-19.6) | 593.4 (582.4-614.2) | 40831 | 3033 | 0 | 3 |
| SERIALIZABLE | hot | 32 | 209.1 (175.7-220.2) | 31.4 (26.9-35.4) | 647.5 (588.2-1469.7) | 41374 | 3291 | 0 | 3 |
| PESSIMISTIC | duplicates | 32 | 444.7 (415.9-446.9) | 18.2 (17.6-19.5) | 81.4 (79.2-87.3) | 0 | 0 | 0 | 3 |
| OPTIMISTIC | duplicates | 32 | 437.0 (428.8-440.6) | 18.9 (18.8-19.1) | 78.5 (76.9-78.7) | 818 | 0 | 0 | 3 |
| SERIALIZABLE | duplicates | 32 | 366.2 (364.2-410.8) | 22.6 (18.9-22.8) | 101.3 (101.3-103.6) | 3342 | 57 | 0 | 3 |

Failed attempts: serialization failures, optimistic conflicts, lock timeouts and deadlocks, each followed by a retry or by a 503. Duplicates: every key sent three times; Posted/s counts first answers only, so it doesn't compare with the other two shapes.
