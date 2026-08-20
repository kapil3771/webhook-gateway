package gateway;

import gateway.security.TenantBearerFilter;
import gateway.security.TenantKeys;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

@Configuration
class GatewaySecurity {
    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, TenantKeys keys) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/dashboard/index.html", "/dashboard/dashboard.css",
                                "/dashboard/dashboard.js").permitAll()
                        .requestMatchers("/v1/operator/**").hasRole("OPERATOR")
                        .requestMatchers("/v1/stream").hasRole("TENANT")
                        .anyRequest().hasAnyRole("OPERATOR", "TENANT"))
                .addFilterBefore(new TenantBearerFilter(keys), BasicAuthenticationFilter.class)
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.ignoringRequestMatchers(
                        "/v1/events", "/v1/endpoints", "/v1/endpoints/*", "/v1/deliveries/*/replay",
                        "/v1/operator/**"))
                .build();
    }
}
