# Evaluation run 927a0319-595f-4c93-86b7-effbb7f66663

Suite: REAL_PROVIDER

Descriptive baseline; manual semantic judgments and execution checks remain separate.

Planned: 12; linked: 12; terminal: 12; admission rejected: 0; incomplete: 0.

Execution complete: true

| Case / trial | Coordination | Task | Persisted task status | Reason |
| --- | --- | --- | --- | --- |
| P01 / 1 | TASK_TERMINAL | 2098743253930041346 | COMPLETED | ANSWERED |
| P02 / 1 | TASK_TERMINAL | 2098743289065725954 | COMPLETED | ANSWERED |
| P03 / 1 | TASK_TERMINAL | 2098743315301097473 | FAILED | COMMON_NOT_FOUND |
| P04 / 1 | TASK_TERMINAL | 2098743324511789058 | COMPLETED | ANSWERED |
| P05 / 1 | TASK_TERMINAL | 2098743359349678081 | COMPLETED | ANSWERED |
| P06 / 1 | TASK_TERMINAL | 2098743377028669442 | COMPLETED | ANSWERED |
| P07 / 1 | TASK_TERMINAL | 2098743411799449602 | COMPLETED | ANSWERED |
| P08 / 1 | TASK_TERMINAL | 2098743446616367106 | COMPLETED | ANSWERED |
| P09 / 1 | TASK_TERMINAL | 2098743481429090306 | COMPLETED | ANSWERED |
| P10 / 1 | TASK_TERMINAL | 2098743507580575746 | COMPLETED | ANSWERED |
| P11 / 1 | TASK_TERMINAL | 2098743550899347457 | COMPLETED | ANSWERED |
| P12 / 1 | TASK_TERMINAL | 2098743585611407362 | COMPLETED | ANSWERED |

Stop reasons: none

Task/Trace evidence is in artifacts/. applicationRevision alone does not attest server build identity.
Expected conditions remain in manifest.json; actual configuration, usage and drift remain per case.

## Layered metrics

| Metric | Value | Scored / denominator |
| --- | --- | --- |
| Completed task rate (execution only) | 0.9166666666666666666666666667 | 11 / 12 |
| Expected behavior pass rate | 0.08333333333333333333333333333 | 1 / 12 |
| Behavior coverage | 0.9166666666666666666666666667 | 11 / 12 |
| Quality pass rate | null | 0 / 0 |
| Quality coverage | 0 | 0 / 11 |
| Hit@K | 1 | 12 / 12 |
| MRR@K | 0.8194444444444444444444444444 | 12 / 12 |

| Case / trial | Behavior | Hit@K | MRR@K | Quality |
| --- | --- | --- | --- | --- |
| P01 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P02 / 1 | NOT_EVALUATED | 1 / PASS | 0.5 / PASS | NOT_EVALUATED |
| P03 / 1 | PASS | 1 / PASS | 1 / PASS | NOT_APPLICABLE |
| P04 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P05 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P06 / 1 | FAIL | 1 / PASS | 0.5 / PASS | NOT_EVALUATED |
| P07 / 1 | FAIL | 1 / PASS | 0.5 / PASS | NOT_EVALUATED |
| P08 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P09 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P10 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P11 / 1 | FAIL | 1 / PASS | 1 / PASS | NOT_EVALUATED |
| P12 / 1 | FAIL | 1 / PASS | 0.3333333333333333333333333333 / PASS | NOT_EVALUATED |

Retrieval execution failures: 0
Usage exact / known partial or estimated / missing: 12 / 0 / 0
Known observed tokens: 39158
Judgment revision: 0
Report hash: 3081a6feed30a09ce5a3ea916866790c57d0b2c66f8149201abc7b8de3ec2e26

Missing values remain null. Failed and unobserved cases remain in the planned denominator.
No stable improvement, causal attribution or significance conclusion is produced.
