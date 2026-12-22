# When should a Replicant Session yield its delivery worker?

The [broker](../../README.md#server-side-broker-scheduling) gives each
[Replicant Session](../glossary/README.md#replicant-session) a turn to send queued packets. A worker holds
the connection lock and processes up to 64 packets by default. At the end of the turn, it releases the lock
and puts the session back in the queue if packets remain.

## Why it matters

The worker waits up to ten seconds for each WebSocket text write to complete. If a write times out,
Replicant retires the connection and schedules cleanup on a separate executor.

A slow connection can keep its worker busy for minutes without timing out. For example, if each of 64
packets takes nine seconds to send, one turn lasts nine minutes and 36 seconds. If every worker is busy
with a turn like this, other sessions wait even when their clients could receive data immediately.

## Why deferred

Before the write timeout was introduced, a thread dump from a deployment limited to eight concurrent
delivery tasks showed four workers blocked in WebSocket writes and four waiting for application locks
held by those writers. No worker was available to deliver packets to other sessions.

That evidence explains why individual writes need a timeout. It does not show how often slow but successful
writes delay other sessions or how much throughput shorter turns would cost.

## Reconsider when

- Traces show slow, successful writes delaying delivery to other sessions.
- Before changing how the broker schedules delivery across sessions.

## Context

One option is to check elapsed time between packets and end a turn early. The worker would finish the
current write, leave the connection open and requeue the session for another turn.
