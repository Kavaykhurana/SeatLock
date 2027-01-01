package seatlock;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.*;

@Configuration(proxyBeanMethods=false)
@EnableMethodSecurity
class SecurityConfig {
    private final String clientId, secret;
    SecurityConfig(Environment env) {
        clientId = env.getProperty("GOOGLE_CLIENT_ID","");
        secret = env.getProperty("GOOGLE_CLIENT_SECRET","");
    }
    boolean googleEnabled() { return !clientId.isBlank() && !secret.isBlank(); }

    private static void error(HttpServletResponse res,int status,String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"message\":\""+message+"\"}");
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http,Accounts accounts) throws Exception {
        // No cross-origin preflight is allowed. Require a non-simple header on every API mutation.
        http.csrf(c->c.disable()).cors(c->c.disable()).logout(c->c.disable())
            .requestCache(c->c.disable())
            .securityContext(c->c.securityContextRepository(new NullSecurityContextRepository()))
            .exceptionHandling(e->e.authenticationEntryPoint((req,res,ex)->error(res,401,"Sign in required"))
                .accessDeniedHandler((req,res,ex)->error(res,403,"Access denied")))
            .authorizeHttpRequests(auth->auth
                .dispatcherTypeMatchers(DispatcherType.ERROR,DispatcherType.ASYNC).permitAll()
                .requestMatchers("/livez","/readyz","/actuator/health","/actuator/health/**","/actuator/prometheus").permitAll()
                .requestMatchers("/actuator/**").denyAll()
                .requestMatchers(HttpMethod.GET,"/api/auth/config","/api/events","/api/events/*","/api/events/*/seats","/api/stream").permitAll()
                .requestMatchers(HttpMethod.POST,"/api/auth/login","/api/auth/register","/api/auth/refresh","/api/auth/logout").permitAll()
                .requestMatchers("/api/users","/api/users/**").hasRole("ADMIN")
                .requestMatchers("/api/analytics","/api/checkin","/api/checkin/preview","/api/venues","/api/venues/**","/api/events","/api/events/*").hasAnyRole("ORGANIZER","ADMIN")
                .requestMatchers("/api/**").authenticated()
                .anyRequest().permitAll())
            .addFilterBefore(new OncePerRequestFilter() {
                @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
                        throws IOException,ServletException {
                    if (!Set.of("GET","HEAD","OPTIONS").contains(req.getMethod())
                            && !"SeatLock".equals(req.getHeader("X-Requested-With"))) {
                        error(res,403,"Missing SeatLock request header");
                        return;
                    }
                    if (req.getServletPath().startsWith("/api/")) {
                        var user = accounts.authenticate(Accounts.cookie(req,"SL_ACCESS"));
                        if (user!=null) {
                            var role = new SimpleGrantedAuthority("ROLE_"+user.role());
                            SecurityContextHolder.getContext().setAuthentication(
                                UsernamePasswordAuthenticationToken.authenticated(Long.toString(user.id()),null,List.of(role)));
                        }
                    }
                    chain.doFilter(req,res);
                }
            }, AnonymousAuthenticationFilter.class);
        if (googleEnabled()) {
            var registration = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                    .clientId(clientId).clientSecret(secret).scope("openid","email","profile").build();
            http.oauth2Login(o->o.clientRegistrationRepository(new InMemoryClientRegistrationRepository(registration))
                .failureUrl("/?login=failed")
                .successHandler((req,res,auth)->{
                    OidcUser google = (OidcUser)auth.getPrincipal();
                    if (req.getSession(false)!=null) req.getSession().invalidate();
                    if (Boolean.TRUE.equals(google.getEmailVerified()) && google.getEmail()!=null) {
                        try {
                            accounts.login(accounts.google(google.getSubject(),google.getEmail(),google.getFullName()),res);
                            res.sendRedirect("/");
                            return;
                        } catch (DuplicateKeyException existingAccount) {
                            // An email collision must never sign in to a different account.
                        }
                    }
                    res.sendRedirect("/?login=failed");
                }));
        }
        return http.build();
    }
}
