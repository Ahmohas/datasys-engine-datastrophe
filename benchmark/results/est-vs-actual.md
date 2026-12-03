| config | join | tables | estRows | rowsOut | estRows / rowsOut | same in every warm run |
|---|---:|---|---:|---:|---:|---|
| min | 1 | customers+shipments | 1,531 | 1,000 | 1.53 | yes |
| min | 2 | customers+shipments+orders | 233,444 | 100,000 | 2.33 | yes |
| max | 1 | orders+shipments | 15,243,902 | 10,000,000 | 1.52 | yes |
| max | 2 | orders+shipments+customers | 233,444 | 100,000 | 2.33 | yes |
| opt-min | 1 | customers+shipments | 1,531 | 1,000 | 1.53 | yes |
| opt-min | 2 | customers+shipments+orders | 233,444 | 100,000 | 2.33 | yes |
| opt-max | 1 | customers+shipments | 1,531 | 1,000 | 1.53 | yes |
| opt-max | 2 | customers+shipments+orders | 233,444 | 100,000 | 2.33 | yes |
