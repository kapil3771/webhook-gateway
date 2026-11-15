package gateway.delivery;

import gateway.GatewayApplication;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import okhttp3.tls.HandshakeCertificates;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

/** Child JVM entry point for the disposable process-kill benchmark. */
public final class ProcessBenchmarkWorker {
    public static void main(String[] args) throws Exception {
        X509Certificate certificate;
        try (var input = Files.newInputStream(Path.of(args[0]))) {
            certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        var tls = new HandshakeCertificates.Builder().addTrustedCertificate(certificate).build();
        var loopback = InetAddress.getByName("127.0.0.1");
        int port = Integer.parseInt(args[1]);
        var client = WebhookSender.clientBuilder(host -> List.of(loopback))
                .sslSocketFactory(tls.sslSocketFactory(), tls.trustManager())
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .url(chain.request().url().newBuilder().port(port).build()).build()))
                .build();
        var keys = new SigningKeys(ref -> Base64.getEncoder().encodeToString(new byte[32]));
        try (var context = new SpringApplicationBuilder(GatewayApplication.class)
                .web(WebApplicationType.SERVLET).run("--server.port=0", "--gateway.delivery.enabled=false")) {
            var worker = new DeliveryWorker(context.getBean(DeliveryClaimService.class),
                    context.getBean(DeliveryResultService.class), context.getBean(DeliveryRecovery.class),
                    context.getBean(JdbcTemplate.class),
                    new WebhookSender("https://receiver.example/hook", keys, client, 5000));
            while (true) {
                worker.poll();
                Thread.sleep(500);
            }
        }
    }
}
