package com.tomato.support.controller;

import com.tomato.support.dto.SupportAskRequest;
import com.tomato.support.dto.SupportAskResponse;
import com.tomato.support.service.SupportService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support", description = "Grounded Gemini AI customer support with real DB/Redis tool calls")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask a question about your order (e.g. 'Where is my order?' or 'Why is it late?')")
    public ResponseEntity<SupportAskResponse> ask(@Valid @RequestBody SupportAskRequest request) {
        return ResponseEntity.ok(supportService.ask(request));
    }
}
