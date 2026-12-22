# When should a Replicant Session yield its delivery worker?

## Why it matters

A [Replicant Session](../glossary/README.md#replicant-session) can occupy a delivery worker and hold its connection
lock for a long time even when every write succeeds. With the default limit of 64 packets per turn, 64 writes
taking nine seconds each would occupy the worker for nine minutes and 36 seconds. If all workers are busy,
other sessions must wait.

## Why deferred

The incident showed workers stalled while waiting for WebSocket writes to complete. The broker now waits up
to ten seconds for each write to complete. We lack measurements of how often slow, successful writes delay
other sessions or how much throughput shorter turns would cost.

## Reconsider when

- Traces show slow, successful writes delaying delivery to other sessions.
- Before changing how the broker schedules delivery across sessions.

## Context

The [broker](../../README.md#server-side-broker-scheduling) limits each turn by packet count and requeues a
session with pending packets. One option is to also check elapsed time between packets and yield earlier.
This would let the current write finish and keep the connection open.
