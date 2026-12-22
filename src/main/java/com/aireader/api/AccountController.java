package com.aireader.api;

import com.aireader.domain.ReaderPrincipal;
import com.aireader.infrastructure.security.AccountSessions;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class AccountController {
    private final AccountSessions accounts;
    AccountController(AccountSessions accounts) { this.accounts = accounts; }

    @PostMapping("/sessions/login")
    @Operation(tags = "Авторизация и сессии аккаунта", summary = "Войти через Firebase", description = "Пароль передаётся только Firebase SDK. Подтверждение email пока не требуется.")
    AccountSessions.LoginReply login(@RequestAttribute String verifiedAppId, @Valid @RequestBody LoginRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accounts.login(verifiedAppId, request.idToken(), request.deviceLabel(), key);
    }

    @PostMapping("/account/link")
    @Operation(tags = "Авторизация и сессии аккаунта", summary = "Привязать гостевую сессию к аккаунту")
    AccountSessions.LoginReply link(@RequestAttribute String verifiedAppId, @Valid @RequestBody LoginRequest request,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accounts.link(verifiedAppId, authorization, request.idToken(), request.deviceLabel(), key);
    }

    @PostMapping("/sessions/refresh")
    @Operation(tags = "Авторизация и сессии аккаунта", summary = "Обновить токены аккаунта", description = "Bearer refreshToken. Сохраните оба новых токена; повторяйте с тем же Idempotency-Key.")
    AccountSessions.LoginReply refresh(@RequestAttribute String verifiedAppId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return accounts.refresh(verifiedAppId, authorization, key);
    }

    @DeleteMapping("/sessions/current")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(tags = "Авторизация и сессии аккаунта", summary = "Выйти с текущего устройства", description = "Принимает access или refresh текущей сессии, в том числе истёкший access.")
    void logout(@RequestAttribute String verifiedAppId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        accounts.logout(verifiedAppId, authorization);
    }

    @GetMapping("/me")
    @Operation(tags = "Профиль и настройки", summary = "Получить профиль аккаунта")
    AccountSessions.Profile me(@AuthenticationPrincipal ReaderPrincipal principal) { return accounts.me(principal); }

    @PatchMapping("/me")
    @Operation(tags = "Профиль и настройки", summary = "Изменить имя пользователя")
    AccountSessions.Profile update(@AuthenticationPrincipal ReaderPrincipal principal, @Valid @RequestBody ProfileRequest request) {
        return accounts.updateName(principal, request.displayName());
    }

    @PatchMapping("/me/settings")
    @Operation(tags = "Профиль и настройки", summary = "Изменить тему и язык интерфейса")
    AccountSessions.Settings settings(@AuthenticationPrincipal ReaderPrincipal principal, @Valid @RequestBody SettingsRequest request) {
        return accounts.updateSettings(principal, request.theme(), request.uiLanguage(), request.revision());
    }

    @PostMapping("/sessions/revoke-all")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(tags = "Авторизация и сессии аккаунта", summary = "Завершить все сессии аккаунта")
    void revokeAll(@AuthenticationPrincipal ReaderPrincipal principal, @Valid @RequestBody ConfirmationRequest request) {
        accounts.lifecycle(principal, request.idToken(), false);
    }

    @DeleteMapping("/me")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(tags = "Профиль и настройки", summary = "Удалить аккаунт")
    void delete(@AuthenticationPrincipal ReaderPrincipal principal, @Valid @RequestBody ConfirmationRequest request) {
        accounts.lifecycle(principal, request.idToken(), true);
    }

    record LoginRequest(@NotBlank @Size(max = 8192) String idToken, @Size(max = 80) String deviceLabel) { }
    record ConfirmationRequest(@NotBlank @Size(max = 8192) String idToken) { }
    record ProfileRequest(@Size(max = 80) String displayName) { }
    record SettingsRequest(@NotNull @Pattern(regexp = "SYSTEM|LIGHT|DARK") String theme,
            @NotNull @Pattern(regexp = "ru|en") String uiLanguage, @NotNull @PositiveOrZero Long revision) { }
}
