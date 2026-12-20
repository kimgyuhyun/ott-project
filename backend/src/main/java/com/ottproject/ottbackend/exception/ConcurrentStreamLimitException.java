package com.ottproject.ottbackend.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public class ConcurrentStreamLimitException extends RuntimeException {
    private final int limit;
}
