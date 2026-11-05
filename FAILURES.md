# Failure log

| Problem | Resolution |
| --- | --- |
| The shell defaulted to Java 17 and Maven was absent from PATH. | Selected the installed Java 21 via `/usr/libexec/java_home -v 21` and used an installed Maven binary. |
| The default sandbox could reach neither Maven Central for uncached dependencies nor the Docker socket. Docker Desktop was also stopped. | Started Docker Desktop and ran the targeted Maven command with approved network and Docker socket access. |
| The ingest test cleanup omitted the attempt table after the attempt-history migration added a foreign key. | Truncate the attempt table together with deliveries, events, and endpoints so the ingest tests can reset PostgreSQL. |
| An allowlisted hostname with private or unresolved DNS could be saved as an endpoint and would only fail during delivery. | Validate DNS at registration and on outbound resolution through one public-address policy. |
| MockWebServer reconstructed the test request URL with its local hostname, so the new assertion compared a fixture address with the registered destination. | Verify the real TLS handshake and received path and signature. The API separately verifies the registered hostname. |
| A forced database failure returned HTTP 401 because Spring Security challenged the internal error dispatch. | Permit internal error dispatches so an authenticated ingest failure returns its original 500 status. External requests still go through the normal authorization rules. |
| A running Java process occupied host port 8080 and prevented the lab from starting. | Give the lab its own loopback ports 18080, 19090 and 13000. Leave development services alone. |
| Mounting the whole Grafana provisioning directory hid its built-in alert and plugin folders. | Mount only the dashboard and datasource subdirectories and verify provisioning through Grafana. |
| The metrics test tried to use SimpleMeterRegistry as an AutoCloseable and failed compilation. | Close the registry explicitly in a finally block. |
| After a restart Grafana could still see the previous failed scrape even though the containers were healthy. | Poll for a successful Prometheus sample with a bounded timeout before checking the dashboard. |
| A manual restart check expected an ID field from GET /v1/events/{id}. | Fetch by the saved ID and compare the original payload, which is what this route returns. |
| The standalone CI Docker build could not resolve the Spring Boot parent from Maven Central even though the Java job completed verification. | Pass the Java job's verified target directory as the Docker artifact context and run Compose checks in that job. Local builds still compile from source. |
| k6 missed scheduled arrivals in both three-minute runs (26 and 18) and all four short probes. The 2,000 req/s probe hit the 80-VU ceiling. | Keep the zero-drop rule and record failed stages alongside actual throughput. A fresh-database repeat reproduced the misses. All issued requests reconciled with events and jobs. The cause of lower-rate misses remains unresolved. |
| The intermediate preallocation run exhausted 80 VUs at 100 req/s, with an issued request taking 2.06 s. It also exhausted 500 VUs at 2,000 req/s. | Increase the preallocated floor to 256 and size up to 500 across stages. The 100 req/s stage passed with 18,000 events and jobs and zero dropped starts. Higher-rate results still vary, and the source of the latency spikes remains unresolved. |
