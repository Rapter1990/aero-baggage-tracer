# Tracing evidence (AT-20, AT-21)

Output of `python docker/tools/trace_check.py` against the Compose stack, run on 2026-12-14. The images were
built from the work committed as `f2bbe1c`, before its last corrections to OpenAPI example text.

```text
Waiting for every service in Eureka ...
Waiting until the gateway routes to the services ...
  ok: the gateway routes to the journey- and capacity-service
Registered bag 9717890725 through the gateway
AT-20: one trace through gateway, journey-service, Kafka send and consumer
  ok: a trace holds the gateway, the journey-service, the Kafka send and the search-service consumer
  trace 7ffbabd7a7034c0dd31d245146867071: api-gateway (8 span names), journey-service (8 span names), search-service (1 span names)
AT-21: a log line in Loki with the trace's id
  ok: Loki has the registration log line of that request, with trace_id 7ffbabd7a7034c0dd31d245146867071
  1 matching log line(s)
AT-20 on the scan, recovery and capacity paths
  ok: a scan is accepted (got 202)
  ok: a trace holds the gateway, the journey-service outbox and the risk-streams-service span
  ok: a recovery case is opened (got 201)
  ok: a trace holds the gateway, the recovery-service outbox and the search-service consumer
  ok: a capacity resource is changed (got 200)
  ok: a trace holds the gateway and the capacity-service outbox
```

The first trace of that run in Grafana (Tempo):

![Tempo trace](tempo-trace.png)
