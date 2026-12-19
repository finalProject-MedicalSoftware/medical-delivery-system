package id.nevo.monitoring;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.context.SecurityContextHolderFilter;

@Configuration
public class SecurityConfiguration {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    UserDetailsService users(JdbcTemplate jdbc) {
        return username -> jdbc.query(
                "SELECT username, password_hash, role FROM m_user WHERE username = ? AND active",
                rs -> {
                    if (!rs.next()) {
                        throw new UsernameNotFoundException("Unknown user: " + username);
                    }
                    return User.withUsername(rs.getString("username"))
                            .password(rs.getString("password_hash"))
                            .roles(rs.getString("role"))
                            .build();
                },
                username);
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, JdbcTemplate jdbc) throws Exception {
        return http.csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers("/webhooks/simrs/**", "/actuator/health", "/internal/robot-events",
                                "/internal/robot-command-events", "/api/v1/hmi/device/**",
                                "/api/v1/voice/device/**", "/api/v1/robot-maps/upload"))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/error").permitAll()
                        .requestMatchers(HttpMethod.GET, "/internal/robots/*/eligibility").permitAll()
                        .requestMatchers(HttpMethod.POST, "/internal/robot-events").permitAll() // rahasia internal diperiksa di controller
                        .requestMatchers(HttpMethod.POST, "/internal/robot-command-events").permitAll()
                        .requestMatchers("/api/v1/auth/**").permitAll()
                        .requestMatchers("/webhooks/simrs/**").permitAll()
                        .requestMatchers("/api/v1/hmi/admin/**").hasRole("OPERATOR")
                        // Device routes are registered only when the feature is enabled. Each
                        // clinical method performs signed-session authentication itself.
                        .requestMatchers("/api/v1/hmi/device/**").permitAll()
                        // Every device voice request is HTTPS + signed by HmiIntegrationService.
                        .requestMatchers("/api/v1/voice/device/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/voice/logs").hasAnyRole("OPERATOR", "PERAWAT")
                        .requestMatchers("/api/v1/voice/web/**").hasRole("PERAWAT")
                        // Robot belum punya identitas perangkat; endpoint mati kecuali ROBOT_MAP_UPLOAD_ENABLED, token diperiksa di controller.
                        .requestMatchers(HttpMethod.POST, "/api/v1/robot-maps/upload").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/maps/*/robot-package").hasRole("OPERATOR")
                        .requestMatchers("/api/v1/users", "/api/v1/users/**", "/api/v1/activity-log").hasAnyRole("OPERATOR", "PERAWAT")
                        .requestMatchers(HttpMethod.GET, "/api/v1/missions/activity").hasAnyRole("OPERATOR", "PERAWAT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/missions", "/api/v1/missions/manifest", "/api/v1/missions/*/cancel", "/api/v1/missions/schedules").hasRole("PERAWAT")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/missions/schedules/*").hasRole("PERAWAT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/missions/schedules/*/cancel").hasRole("PERAWAT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/simrs/admin/mission/reassign", "/api/v1/simrs/admin/mission/reassign-batch").hasRole("PERAWAT")
                        // Clinical status is written by the simulator outbox, never by a browser user.
                        .requestMatchers(HttpMethod.POST, "/api/v1/integrations/simrs/delivery-status").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/robots/*/return-home").hasAnyRole("OPERATOR", "PERAWAT")
                        .requestMatchers(HttpMethod.POST, "/api/v1/robots/*/commands").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.GET, "/api/v1/robots/registry", "/api/v1/robots/*").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.POST, "/api/v1/robots").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/robots/*").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.POST, "/api/v1/robots/*/disable", "/api/v1/robots/*/archive").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.POST, "/api/v1/maps/import", "/api/v1/maps/*/activate", "/api/v1/maps/*/waypoints").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/maps/*/waypoints/*").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.PATCH, "/api/v1/maps/*/waypoints/*/toggle").hasRole("OPERATOR")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/maps/*/waypoints/*").hasRole("OPERATOR")
                        .requestMatchers("/api/v1/**").hasAnyRole("OPERATOR", "PERAWAT")
                        .requestMatchers("/ws/**").authenticated()
                        .anyRequest().denyAll())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .httpBasic(httpBasic -> httpBasic.disable())
                .addFilterAfter(new SessionAuthorityFilter(jdbc), SecurityContextHolderFilter.class)
                .build();
    }
}
