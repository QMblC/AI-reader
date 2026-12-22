package com.aireader.infrastructure.storage.library;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app.library")
public record LibraryProperties(boolean enabled, @Min(1) int requestsPerMinute,
                                @Min(1) int snapshotMaxEntities, @Min(1024) int snapshotMaxBytes) { }
