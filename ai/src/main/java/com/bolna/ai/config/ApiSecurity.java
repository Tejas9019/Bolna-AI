package com.bolna.ai.config;

import com.bolna.ai.telephony.TwilioRequests;
import com.bolna.ai.telephony.VoiceQueue;
import com.bolna.ai.telephony.CallbackDispatch;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class ApiSecurity {
    @Bean
    InMemoryUserDetailsManager operators(@Value("${spring.security.user.name}") String username,
            @Value("${spring.security.user.password:}") String password) {
        if (password.isBlank()) {
            return new InMemoryUserDetailsManager();
        }
        String encoded = PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password);
        return new InMemoryUserDetailsManager(User.withUsername(username).password(encoded)
                .roles("OPERATOR").build());
    }

    @Bean
    @Order(1)
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/**").authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.POST, TwilioRequests.INBOUND, TwilioRequests.STATUS).permitAll()
                        .requestMatchers(HttpMethod.POST, CallbackDispatch.WEBHOOK + "/**").permitAll()
                        .requestMatchers(HttpMethod.POST, VoiceQueue.BASE + "/**").permitAll()
                        .requestMatchers(HttpMethod.GET, TwilioRequests.MEDIA).permitAll()
                        .anyRequest().hasRole("OPERATOR"))
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/turns/**", TwilioRequests.INBOUND,
                        TwilioRequests.STATUS, TwilioRequests.OUTBOUND, CallbackDispatch.WEBHOOK + "/**",
                        VoiceQueue.BASE + "/**"))
                .build();
    }
}
