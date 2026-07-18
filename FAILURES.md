# Failure log

| Problem | Resolution |
| --- | --- |
| The shell defaulted to Java 17 and Maven was absent from PATH. | Selected the installed Java 21 via `/usr/libexec/java_home -v 21` and used an installed Maven binary. |
| The default sandbox could reach neither Maven Central for uncached dependencies nor the Docker socket. Docker Desktop was also stopped. | Started Docker Desktop and ran the targeted Maven command with approved network and Docker socket access. |
