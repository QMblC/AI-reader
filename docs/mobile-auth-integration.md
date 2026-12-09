# Вход в аккаунт AI Reader: Android и iOS

Backend реализует аккаунты поверх существующих гостевых сессий. Регистрация и вход по email/паролю выполняются клиентским Firebase Authentication SDK. Backend получает только Firebase ID token и выдаёт собственные токены приложения.

Подтверждение почты, смена и восстановление пароля отложены на следующий этап. `emailVerified: false` не ограничивает текущий вход. Email — атрибут внешней личности, не ключ для объединения аккаунтов. Пока backend принимает только Firebase-вход с `sign_in_provider=password`, не анонимный или социальный вход.

## Настройка backend

1. В том же Firebase-проекте, который используется для App Check, включите Authentication → Email/Password. Подключите Firebase Authentication SDK к существующим Android/iOS приложениям.
2. Задайте серверные параметры из `.env.example`:

   ```dotenv
   AUTH_ENABLED=true
   AUTH_FIREBASE_PROJECT_ID=your-project-id
   AUTH_REPLY_ENCRYPTION_KEY=<base64-of-32-random-bytes>
   GOOGLE_APPLICATION_CREDENTIALS=C:/private/firebase-admin.json
   ```

   `AUTH_FIREBASE_PROJECT_ID` — строковый Project ID, а `APP_CHECK_PROJECT_NUMBER` — числовой номер этого же проекта. Серверный файл Admin SDK не добавляйте в Git и мобильные сборки. Можно использовать Application Default Credentials без файла при наличии настроенной серверной среды. Путь из `.env` также поддерживается.
3. Ключ шифрования должен быть постоянным между перезапусками и одинаковым на экземплярах backend. Он защищает краткоживущие ответы повторных запросов входа и refresh. Сгенерировать ключ в PowerShell:

   ```powershell
   $authKeyBytes = New-Object byte[] 32
   [System.Security.Cryptography.RandomNumberGenerator]::Fill($authKeyBytes)
   [Convert]::ToBase64String($authKeyBytes)
   ```

4. По умолчанию `AUTH_ENABLED=false`: гостевой доступ работает без настройки Firebase Admin. При включении обязательны Project ID и ключ шифрования; Firebase Admin подключается при первой операции входа. У аккаунта access действует 15 минут, сессия — 30 дней. Даты в ответе имеют приоритет. Refresh и link не продлевают исходную сессию.
5. Backend должен иметь HTTPS-доступ к Firebase для проверки отзыва, обновления публичных ключей и работы Admin SDK. Реальный вход требует корректных серверных учётных данных.

## Общий HTTP-контракт

Для всех `/api/v1/**` обязателен `X-Firebase-AppCheck`. Для доступа к защищённым данным передавайте `Authorization: Bearer <accessToken AI Reader>`. Firebase ID token не подходит для обычных API. Cookie не используются.

| Операция | Метод и путь | Bearer | JSON |
| --- | --- | --- | --- |
| Вход на устройстве | `POST /api/v1/sessions/login` | Не нужен | `idToken`, необязательный `deviceLabel` до 80 символов |
| Переход гостя в аккаунт | `POST /api/v1/account/link` | Текущий гостевой access | `idToken`, необязательный `deviceLabel` |
| Обновление пары | `POST /api/v1/sessions/refresh` | Refresh аккаунта | Тело не требуется |
| Профиль | `GET /api/v1/me` | Access аккаунта | — |
| Изменение имени | `PATCH /api/v1/me` | Access аккаунта | `displayName` до 80 символов, null очищает имя |
| Настройки | `PATCH /api/v1/me/settings` | Access аккаунта | `theme: SYSTEM/LIGHT/DARK`, `uiLanguage: ru/en`, `revision` |
| Выход с устройства | `DELETE /api/v1/sessions/current` | Access или refresh своей сессии | — |
| Выход со всех устройств | `POST /api/v1/sessions/revoke-all` | Access аккаунта | Свежий `idToken` после повторного входа |
| Удаление аккаунта | `DELETE /api/v1/me` | Access аккаунта | Свежий `idToken` после повторного входа |

`login`, `link` и `refresh` требуют заголовок `Idempotency-Key` — новый UUID для каждой новой операции. При повторе той же операции после сетевого сбоя используйте прежний UUID и исходные параметры/refresh. Не повторяйте запрос с новым UUID, если исход неясен.

Пример входа:

```http
POST /api/v1/sessions/login
Content-Type: application/json
X-Firebase-AppCheck: <app-check-token>
Idempotency-Key: 34ae2a35-c60c-4cb0-976e-23da706c4e82

{"idToken":"<firebase-id-token>","deviceLabel":"My phone"}
```

Ответ login/link/refresh имеет одинаковую структуру (`200`):

```json
{
  "tokenType": "Bearer",
  "accessToken": "<opaque-access-token>",
  "accessExpiresAt": "2026-12-09T15:15:00Z",
  "refreshToken": "<opaque-refresh-token>",
  "sessionExpiresAt": "2027-01-08T15:00:00Z",
  "sessionId": "dd5735d2-a265-4bd0-9e40-321192baf89e",
  "user": {
    "id": "f3654cfe-3625-49e1-9c64-0fba22e5782d",
    "displayName": null,
    "email": "reader@example.com",
    "emailVerified": false,
    "settings": {"theme":"SYSTEM","uiLanguage":"ru","revision":0}
  }
}
```

## Порядок работы приложения

1. При первом запуске сохраните гостевой режим из [существующего контракта](mobile-guest-integration.md).
2. Для регистрации вызовите `createUserWithEmailAndPassword` в SDK Android либо соответствующий `createUser` SDK iOS. Для входа используйте SDK `signIn`. Передавайте пароль только Firebase. Получите ID token текущего пользователя.
3. При наличии действующей гостевой сессии используйте `account/link`, чтобы сохранить доступ к текущим результатам. Если сессии нет или она истекла, используйте `sessions/login`.
4. Сохраните refresh, sessionId, user.id, сроки и сведения о незавершённой операции в защищённом хранилище. Access держите в памяти. На Android используйте шифрование ключом Keystore, на iOS — Keychain без синхронизации секретов на другие устройства. Исключите секреты из резервных копий, логов и crash reporting.
5. На всех устройствах аккаунт определяется одним `user.id`; каждая новая login-операция создаёт отдельную сессию, привязанную к Firebase App ID соответствующей платформы. `deviceLabel` — только отображаемая подпись, не доказательство устройства.
6. После перезапуска получите access через `sessions/refresh`. Выполняйте только один refresh одновременно для всех ожидающих запросов. Refresh одноразовый: атомарно замените оба токена и завершите сохранённую операцию.
7. Если ответ refresh потерялся, повторите старый refresh с тем же `Idempotency-Key` в течение двух минут. Сервер вернёт ту же пару. Старый refresh с другим ключом отзывает всю сессию как возможная кража. После истечения окна восстановления выполните новый login через действительный вход Firebase.
8. При `401` от обычного запроса обновите токены и повторите исходный запрос один раз. Не выполняйте бесконечный цикл refresh. Для повторов генерации сохраняйте исходное тело запроса.
9. При выходе вызовите `sessions/current`, очистите активные токены и завершите вход SDK Firebase. Logout принимает refresh и истёкший access пока сама сессия не истекла; refresh предпочтителен. Если сеть недоступна, скройте аккаунт локально, сохраните защищённое задание отзыва и повторите после восстановления сети. Успех серверного отзыва не показывайте до ответа `204`.
10. После явного выхода не выполняйте автоматический login через оставшийся вход Firebase. Разделяйте локальные данные по гостевому разделу и user.id; не переносите данные аккаунта A в B.

## Что сохраняется при переходе из гостя

`account/link` сохраняет sessionId, срок сессии и область временного кэша. Старые гостевые токены отзываются, а текущие анализы/иллюстрации остаются доступны по новой паре. Расход гостя переносится в общую квоту аккаунта один раз. Регистрация не обнуляет лимит. Новое устройство имеет общую квоту аккаунта, но не получает временные результаты другой сессии.

Существующий `/guest-sessions/refresh` остаётся без ротации для гостей. После link его нельзя использовать: переключитесь на `/sessions/refresh`. Привязанную к A сессию нельзя перепривязать к B — сначала выход, затем новый login.

Импорт библиотеки и синхронизация локальных книг пока не реализованы: в этом backend нет соответствующего API. Вход не должен зависеть от будущего импорта.

## Ошибки и действия клиента

Ответы ошибок — `application/problem+json`, поля `code`, `requestId`; `429` содержит `Retry-After`.

| HTTP / code | Действие |
| --- | --- |
| `401 GUEST_ACCESS_INVALID`, `ACCESS_INVALID` | Обновить подходящую пару и повторить запрос один раз |
| `401 REFRESH_INVALID`, `REFRESH_REUSED`, `SESSION_REVOKED`, `IDENTITY_TOKEN_INVALID` | Прекратить повторы старой пары; восстановить или повторить вход Firebase, затем login |
| `401 IDENTITY_PROVIDER_NOT_ALLOWED` | Использовать вход email/password; другие провайдеры пока не подключены |
| `401 RECENT_LOGIN_REQUIRED` | Повторно войти через SDK, получить ID token с новым auth_time; обычного обновления ID token недостаточно |
| `403 ACCOUNT_REQUIRED` | Гость должен войти в аккаунт |
| `403 ACCOUNT_BLOCKED`, `ACCOUNT_DELETED` | Прекратить доступ к этому аккаунту |
| `409 SESSION_ALREADY_LINKED` | Не перепривязывать сессию, выполнить выход и новый login |
| `409 IDEMPOTENCY_CONFLICT` | Не менять параметры незавершённой операции с тем же ключом |
| `409 SETTINGS_CONFLICT` | Заново прочитать `/me` и применить изменение к новой revision |
| `400 IDEMPOTENCY_KEY_REQUIRED` | Передать UUID в `Idempotency-Key` |
| `429 AUTH_RATE_LIMIT`, `USER_QUOTA_EXCEEDED` | Выждать `Retry-After`; смена устройства не увеличивает квоту |
| `503 IDENTITY_PROVIDER_UNAVAILABLE`, `ACCOUNT_ACTION_PENDING` | Сохранить локальные учётные данные, применить задержку; не считать сеть причиной удаления аккаунта |
| `503 ACCOUNTS_DISABLED` | В этом окружении backend ещё не включён вход в аккаунт |

Блокировка аккаунта также приводит к отказу существующих access-токенов. При refresh сервер сверяет отзыв и блокировку Firebase. Внешний отзыв у провайдера может оставить уже выданный access действительным до его истечения, максимум 15 минут. Локальный logout/revoke-all/удаление запрещают новые запросы сразу после фиксации в БД.

Revoke-all и удаление требуют `auth_time` не старше пяти минут, причём подтверждённая внешняя личность должна совпадать с владельцем сессии. Ответ `202` означает: доступ уже закрыт, внешняя операция поставлена в очередь с повторами. После revoke-all новый login станет доступен после завершения фонового отзыва и нового подтверждения входа. При удалении профиль остаётся DELETING до подтверждённого удаления Firebase-пользователя и серверных данных. Поздние результаты запущенной генерации не публикуются для удалённой сессии; временные файлы удаляются при завершении задачи или обслуживании хранилища. На выключенном телефоне локальные копии автоматически не стираются.

## Проверка

Запустите `./mvnw test` с `AI_READER_POSTGRES_TEST_URL`, `AI_READER_POSTGRES_TEST_USERNAME`, `AI_READER_POSTGRES_TEST_PASSWORD`, указывающими на отдельную тестовую PostgreSQL. Тесты очищают данные выбранной базы. GitHub Actions поднимает отдельную PostgreSQL и запускает в том числе интеграционные проверки; внешних секретов Firebase они не требуют.

Проверены гостевая совместимость, миграция V2 → V3, вход без подтверждения email, конкурентный вход, link и сохранение квот, refresh/replay, отзыв, настройки и удаление с повтором при сбое Firebase. Проверка реальных Firebase-учётных данных, release-сборок Android/iOS и защищённого хранилища должна выполняться после настройки проекта и подключения мобильных исходников.

Основание серверной проверки: [Firebase Admin setup](https://firebase.google.com/docs/admin/setup), [проверка ID token](https://firebase.google.com/docs/auth/admin/verify-id-tokens), [отзыв сессий](https://firebase.google.com/docs/auth/admin/manage-sessions).
