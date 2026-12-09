package com.aireader.domain;

import java.util.UUID;

/** Identity and the device session are distinct. Temporary AI results belong to cacheScope. */
public record ReaderPrincipal(UUID userId, UUID sessionId, String appId, String cacheScope) { }
