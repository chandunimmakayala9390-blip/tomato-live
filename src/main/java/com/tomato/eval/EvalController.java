package com.tomato.eval;

import com.tomato.eval.dto.EvalActorsRequest;
import com.tomato.eval.dto.EvalActorsResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
@Tag(name = "Evaluation Hooks", description = "Automated evaluation test hooks (enabled only when EVAL_ENDPOINTS_ENABLED=true)")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Operation(summary = "Create evaluation riders, restaurants, and customers near given coordinates")
    public ResponseEntity<EvalActorsResponse> createActors(
            @Valid @RequestBody EvalActorsRequest request,
            @RequestHeader(name = "X-Isolate-Simulation", defaultValue = "false") boolean isolate) {
        return ResponseEntity.ok(evalService.createActors(request, isolate));
    }
}
