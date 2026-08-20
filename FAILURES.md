# Failure log

| Problem | Resolution |
| --- | --- |
| The shell defaulted to Java 17 and Maven was absent from PATH. | Selected the installed Java 21 via `/usr/libexec/java_home -v 21` and used an installed Maven binary. |
| The default sandbox could reach neither Maven Central for uncached dependencies nor the Docker socket. Docker Desktop was also stopped. | Started Docker Desktop and ran the targeted Maven command with approved network and Docker socket access. |
| The ingest test cleanup omitted the attempt table after the attempt-history migration added a foreign key. | Truncate the attempt table together with deliveries, events, and endpoints so the ingest tests can reset PostgreSQL. |
| An allowlisted hostname with private or unresolved DNS could be saved as an endpoint and would only fail during delivery. | Validate DNS at registration and on outbound resolution through one public-address policy. |
| MockWebServer reconstructed the test request URL with its local hostname, so the new assertion compared a fixture address with the registered destination. | Verify the real TLS handshake and received path and signature. The API separately verifies the registered hostname. |
| A forced database failure returned HTTP 401 because Spring Security challenged the internal error dispatch. | Permit internal error dispatches so an authenticated ingest failure returns its original 500 status. External requests still go through the normal authorization rules. |
