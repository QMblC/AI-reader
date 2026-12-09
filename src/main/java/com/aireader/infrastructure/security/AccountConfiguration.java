package com.aireader.infrastructure.security;

import com.aireader.application.port.IdentityProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AccountProperties.class)
class AccountConfiguration {
    @Bean
    IdentityProvider identityProvider(AccountProperties properties, Clock clock) {
        return new FirebaseIdentityProvider(properties, clock);
    }
}
