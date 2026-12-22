package com.aireader.infrastructure.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem.HttpMethod;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.tags.Tag;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {
    @Bean
    OpenAPI readerOpenApi() {
        return new OpenAPI()
                .addTagsItem(new Tag().name("Гостевые сессии").description("Создание гостевой сессии и обновление её токена доступа"))
                .addTagsItem(new Tag().name("Авторизация и сессии аккаунта").description("Вход через Firebase, привязка гостя, обновление токенов и завершение сессий"))
                .addTagsItem(new Tag().name("Профиль и настройки").description("Профиль пользователя, настройки интерфейса и удаление аккаунта"))
                .addTagsItem(new Tag().name("Анализ текста").description("Контекстный перевод и объяснение выделенной фразы"))
                .addTagsItem(new Tag().name("Иллюстрации").description("Создание иллюстрации, статус генерации и готовое изображение"))
                .addTagsItem(new Tag().name("Книги").description("Добавление, поиск, редактирование, удаление и восстановление книг аккаунта"))
                .addTagsItem(new Tag().name("Чтение и прогресс").description("Прочтения книги, позиция EPUB и импорт гостевого прочтения"))
                .addTagsItem(new Tag().name("История и статистика чтения").description("История прочтений и сводка пользователя"))
                .addTagsItem(new Tag().name("Сохранённые переводы").description("Избранные переводы аккаунта и импорт гостевых переводов; хранятся независимо от AI-кэша"))
                .addTagsItem(new Tag().name("Синхронизация библиотеки").description("Полные снимки библиотеки и изменения после курсора"))
                .components(new Components()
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
                        + "Мобильный клиент подтверждает приложение и открывает гостевую сессию перед использованием ИИ. "
                        + "Библиотека аккаунта хранит историю чтения, прогресс EPUB и избранные переводы постоянно; включается LIBRARY_ENABLED."));
    }

    @Bean
    OpenApiCustomizer mobileApiSecurity() {
        return api -> api.getPaths().forEach((path, item) -> {
            if (path.startsWith("/api/v1/")) {
                var requirement = new SecurityRequirement().addList("appCheck");
                if (!"/api/v1/guest-sessions".equals(path) && !"/api/v1/sessions/login".equals(path)) {
                    requirement.addList("guestToken");
                }
                item.readOperationsMap().forEach((method, operation) -> {
                    operation.addSecurityItem(requirement);
                    if (path.equals("/api/v1/sessions/login") || path.equals("/api/v1/account/link") || path.equals("/api/v1/sessions/refresh")) {
                        operation.addParametersItem(new Parameter().in("header").name("Idempotency-Key").required(true)
                                .description("UUID операции. При сетевом повторе сохраните тот же ключ.")
                                .schema(new StringSchema().format("uuid")));
                    }
                    boolean library = path.startsWith("/api/v1/library/") || path.startsWith("/api/v1/me/saved-translations");
                    if (library && method != HttpMethod.GET) {
                        operation.addParametersItem(new Parameter().in("header").name("Idempotency-Key").required(true)
                                .description("UUID команды; повтор требует того же тела, пути и If-Match.").schema(new StringSchema().format("uuid")));
                        if (path.contains("/books/{bookId}") || path.contains("/reading-runs/{runId}") || method == HttpMethod.DELETE) {
                            operation.addParametersItem(new Parameter().in("header").name("If-Match").required(true)
                                    .description("Ревизия изменяемой сущности в двойных кавычках, например \"7\". Устаревшая — 412.").schema(new StringSchema()));
                        }
                    }
                });
            }
        });
    }
}
