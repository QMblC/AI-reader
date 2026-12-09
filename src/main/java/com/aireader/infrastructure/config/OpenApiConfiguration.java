package com.aireader.infrastructure.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.media.StringSchema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {
    @Bean
    OpenAPI readerOpenApi() {
        return new OpenAPI().components(new Components()
                .addSecuritySchemes("appCheck", new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                        .in(SecurityScheme.In.HEADER).name("X-Firebase-AppCheck"))
                .addSecuritySchemes("guestToken", new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")))
                .info(new Info()
                .title("AI Reader API")
                .version("1.0")
                .description("API контекстного анализа и иллюстраций. Перевод и объяснение — на русском. "
                        + "В зависимости от конфигурации сервера используется Yandex "
                        + "или локальная заглушка анализа в демонстрационном режиме. Иллюстрации включаются отдельно. "
                        + "PostgreSQL и локальные файлы хранят результаты до 48 часов. "
                        + "Мобильный клиент подтверждает приложение и открывает гостевую сессию перед использованием ИИ."));
    }

    @Bean
    OpenApiCustomizer mobileApiSecurity() {
        return api -> api.getPaths().forEach((path, item) -> {
            if (path.startsWith("/api/v1/")) {
                var requirement = new SecurityRequirement().addList("appCheck");
                if (!"/api/v1/guest-sessions".equals(path) && !"/api/v1/sessions/login".equals(path)) {
                    requirement.addList("guestToken");
                }
                item.readOperations().forEach(operation -> {
                    operation.addSecurityItem(requirement);
                    if (path.equals("/api/v1/sessions/login") || path.equals("/api/v1/account/link") || path.equals("/api/v1/sessions/refresh")) {
                        operation.addParametersItem(new Parameter().in("header").name("Idempotency-Key").required(true)
                                .description("UUID операции. При сетевом повторе сохраните тот же ключ.")
                                .schema(new StringSchema().format("uuid")));
                    }
                });
            }
        });
    }
}
