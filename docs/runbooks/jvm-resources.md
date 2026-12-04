# JVM resources

First-response runbook for heap, garbage collection, thread and file-descriptor pressure of the
backend (remediation steps R6.3 and R8.6).

## Trigger

- `HookRelayJvmHeapHigh`: more than 90 % of the maximum heap in use for 10 minutes.
- Symptoms: long GC pauses, an exit through `-XX:+ExitOnOutOfMemoryError` (the container restarts),
  `HookRelayTargetDown` after an out-of-memory exit.

## Severity

Warning. An out-of-memory exit restarts the instance; in-flight claims are recovered after their
lease, so deliveries are delayed and may be sent twice, not lost.

## Diagnosis

```promql
sum by (instance) (jvm_memory_used_bytes{area="heap"}) / sum by (instance) (jvm_memory_max_bytes{area="heap"} > 0)
max by (instance, gc) (jvm_gc_pause_seconds_max)
sum by (instance) (rate(jvm_gc_pause_seconds_sum[5m]))
jvm_threads_live_threads
process_files_open_files / process_files_max_files
process_cpu_usage
```

The heap maximum is 75 % of the container's memory limit (`-XX:MaxRAMPercentage=75.0` in the
image).

```shell
docker stats --no-stream
docker compose logs --since 1h backend | grep -E "OutOfMemoryError|Terminating due to java.lang.OutOfMemoryError" | tail -5
```

```sql
SELECT count(*) FROM deliveries WHERE status = 'IN_PROGRESS';
```

## Actions

1. Raise the container's memory limit (the heap follows it, `-XX:MaxRAMPercentage=75.0`) in the
   deployment's Compose configuration, then recreate the instance:
   `docker compose up -d --no-deps backend` (a restart keeps the old limit).
2. Heap grows with in-flight work: compare with the worker and pool panels; lower concurrency
   instead of raising memory without limit ([worker-saturation.md](worker-saturation.md)).
3. File descriptors near the limit: check the webhook HTTP pool and Tomcat connection counts before
   raising `ulimit`.

4. Heap dumps: take none without the maintainer's approval. A dump holds event payloads and
   secrets in memory, so it is sensitive data: write it only to an encrypted location, never attach
   it to a ticket, delete it after use. The class histogram
   (`jcmd 1 GC.class_histogram | head -30`) is the safe first look.

## Verification

- Heap use stays under 90 % after the next full GC and the alert resolves; no restarts in
  `changes(process_start_time_seconds[1h])`.

## Rollback

Restore the previous memory limit and recreate the instance with
`docker compose up -d --no-deps backend`.

## Escalation

Escalate to the HookRelay maintainer when heap use grows steadily without load growth (a possible
leak) or when instances restart for memory more than once a day. Paging and contacts: [incident-response.md](incident-response.md#alert-routing-and-paging).
