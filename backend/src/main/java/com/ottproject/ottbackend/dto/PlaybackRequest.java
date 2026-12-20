package com.ottproject.ottbackend.dto;

import jakarta.validation.constraints.Pattern;

public record PlaybackRequest(
        @Pattern(regexp = "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") String playbackId) {}
