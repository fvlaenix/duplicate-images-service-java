# Manifests for Prometheus (QUEEMPORIUM-33)

| File | What |
|------|------|
| `duplicate-images-metrics-service.yaml` | Service with the port `metrics` (9090) for the pods of `Deployment/duplicate-images` |
| `duplicate-images-servicemonitor.yaml`  | ServiceMonitor (`release: prometheus`, port `metrics`, `/metrics`, 30s) |

The files only lie here. They are **not applied by CI or by the build**; applying to the cluster goes through the
procedure of the infrastructure hub (a plan with diff, check and rollback, and an explicit "yes" of the owner).
The metrics port is already inside the service: it needs a new image, not a change of the Deployment.

Order: roll out the image → check the selector of the Service against the live pods (see the comment in the file) →
apply the Service → apply the ServiceMonitor → in Prometheus the target `discord/duplicate-images` is `up`
and `duplicate_group_rows` has values. Rollback: delete the two objects, nothing else depends on them.
List of metrics and queries: [doc/metrics.md](../../doc/metrics.md).
