package com.ottproject.ottbackend.controller;

import com.ottproject.ottbackend.dto.PlaybackRequest;
import com.ottproject.ottbackend.service.PlaybackSlotService;
import com.ottproject.ottbackend.util.SecurityUtil;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/playback")
public class PlaybackController {
    private final PlaybackSlotService slots;
    private final SecurityUtil securityUtil;

    @PostMapping("/heartbeat")
    public ResponseEntity<Void> heartbeat(@Valid @RequestBody PlaybackRequest request, HttpSession session) {
        slots.acquire(securityUtil.requireCurrentUserId(session), session.getId(), request.playbackId());
        return ResponseEntity.ok().build();
    }

    @PostMapping("/release")
    public ResponseEntity<Void> release(@Valid @RequestBody PlaybackRequest request, HttpSession session) {
        slots.release(securityUtil.requireCurrentUserId(session), session.getId(), request.playbackId());
        return ResponseEntity.ok().build();
    }
}
